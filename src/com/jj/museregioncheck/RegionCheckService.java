package com.jj.museregioncheck;

import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserManager;

/**
 * 常驻前台服务 v5:每 5 分钟检测,网络切换/解锁屏幕立即重检(10 秒防抖);
 * v12 目标应用在前台且「前台加密监测」开启时切快速模式(每 30 秒
 * 轻量探测、5 分钟全量,网络变化立即全量),目标离开前台恢复 5 分钟。
 * v20 轻量探测只测 Cloudflare trace+muse.ai,异常立即全量复检,
 * 避免 30 秒全量轮询触发 IP 源限流。加密仅在目标前台时,
 * 耗电/流量只在用 Muse 期间略增。
 * 常驻通知显示结论+国家+上次检测时间。变红/恢复绿通知由
 * RegionChecker.handleTransition 统一发送。
 * v13 息屏监听:动态注册 ACTION_SCREEN_OFF(清单注册收不到),
 * 息屏即强停全部拦截目标(不弹警告/不发高优先级通知);
 * ACTION_SCREEN_ON/解锁清本次息屏标记。服务(重)启动时补查
 * 屏幕状态,息屏中启动则补执行一次。
 * 保活:START_STICKY + 每分钟心跳(deviceProtectedStorage)+
 * 任务被划掉时安排 job/闹钟重启 + directBootAware(解锁前可启动,
 * 未解锁时只写心跳,等 USER_UNLOCKED 再检测,避免读不到加密存储)。
 */
public class RegionCheckService extends Service {

    public static final String ACTION_CHECK =
            "com.jj.museregioncheck.ACTION_CHECK";
    /** v6 一键恢复:重新注册网络回调与解锁广播。 */
    public static final String ACTION_REREGISTER =
            "com.jj.museregioncheck.ACTION_REREGISTER";
    private static final long INTERVAL_MS = 5L * 60L * 1000L;
    /** v12 前台加密监测间隔。 */
    public static final long FAST_INTERVAL_MS = 30L * 1000L;

    // v12 无障碍报告的目标前台状态(进程级,服务重启后仍有效)
    private static volatile boolean targetForeground = false;
    private volatile boolean fastMode = false;

    private static RegionCheckService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver unlockReceiver;
    private volatile boolean running = false;
    private long lastTriggerMs = 0;

    private final Runnable periodic = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (fastMode) triggerFastTick();
            else triggerCheck(false);
            handler.postDelayed(this,
                    fastMode ? FAST_INTERVAL_MS : INTERVAL_MS);
        }
    };

    private final Runnable heartbeatTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            KeepAlive.heartbeat(RegionCheckService.this, "service");
            // v22 无障碍被关(拦截失效)守卫:每分钟查,异常通知一次
            KeepAlive.checkAccessibilityGuard(RegionCheckService.this);
            handler.postDelayed(this, 60L * 1000L);
        }
    };

    public static boolean isRunning() {
        RegionCheckService s = instance;
        return s != null && s.running;
    }

    /** v12 当前是否处于前台加密监测(主界面/通知显示用)。 */
    public static boolean isFastMode() {
        RegionCheckService s = instance;
        return s != null && s.running && s.fastMode;
    }

    /** v12 无障碍发现目标进/出前台时调用。 */
    public static void setTargetForeground(boolean foreground) {
        targetForeground = foreground;
        RegionCheckService s = instance;
        if (s != null && s.running) {
            s.handler.post(new Runnable() {
                @Override public void run() { s.applyFastMode(); }
            });
        }
    }

    /** v12 「前台加密监测」开关变化后重新评估。 */
    public static void refreshFastMode() {
        RegionCheckService s = instance;
        if (s != null && s.running) {
            s.handler.post(new Runnable() {
                @Override public void run() { s.applyFastMode(); }
            });
        }
    }

    /**
     * 进入/退出快速模式:进入时立即检测一次并改 30 秒周期;
     * 退出恢复 5 分钟周期。常驻通知同步标注。
     */
    private void applyFastMode() {
        if (!running) return;
        boolean want = targetForeground
                && RegionChecker.fastMonitor(this);
        if (want == fastMode) return;
        fastMode = want;
        handler.removeCallbacks(periodic);
        if (fastMode) {
            triggerCheck(true);
            handler.postDelayed(periodic, FAST_INTERVAL_MS);
        } else {
            handler.postDelayed(periodic, INTERVAL_MS);
        }
        updateResident(RegionChecker.prefs(this).getString(
                RegionChecker.KEY_STATE_TEXT, "🟡 正在检测当前出口…"));
    }

    private boolean userUnlocked() {
        UserManager um = (UserManager) getSystemService(USER_SERVICE);
        return um == null || um.isUserUnlocked();
    }

    /** 其他组件触发的检测完成后,同步刷新常驻通知。 */
    public static void onExternalResult(RegionChecker.Result r) {
        RegionCheckService s = instance;
        if (s != null && s.running) {
            s.updateResident(r.residentText());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Notifications.ensureChannels(this);
        KeepAlive.heartbeat(this, "service");
        KeepAlive.recordFgsStart(this);
        String text = userUnlocked()
                ? RegionChecker.prefs(this).getString(
                        RegionChecker.KEY_STATE_TEXT, "🟡 正在检测当前出口…")
                : "🟡 设备未解锁,解锁后检测当前出口…";
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_RESIDENT,
                    Notifications.residentNotification(this, text),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(Notifications.ID_RESIDENT,
                    Notifications.residentNotification(this, text));
        }
        running = true;

        registerListeners();
        // v13 服务(重)启动补查:息屏中被拉起则补执行息屏关闭;
        // 屏幕亮着只清本次息屏标记
        TargetStopper.checkScreenStateFallback(this, "常驻服务启动补查");
        handler.postDelayed(heartbeatTask, 60L * 1000L);
        // v12 服务重启时目标可能仍在前台,直接进快速模式
        if (targetForeground) applyFastMode();
    }

    /** 注册网络切换回调 + 解锁广播(v6 一键恢复可重复调用,先注销旧的)。 */
    private void registerListeners() {
        unregisterListeners();
        ConnectivityManager cm = (ConnectivityManager)
                getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            // 网络恢复:清失败退避并立即重检
                            RegionChecker.clearNetworkBackoff();
                            triggerCheck(true);
                        }
                    });
                }
                // v21 VALIDATED/CAPTIVE 变化立即复检:门户登录完成
                // (未验证→已验证)马上重探;验证丢失马上黄灯拦截,
                // 不等 5 分钟周期。只在状态翻转时触发防抖动刷屏。
                private Boolean lastValidated;
                @Override public void onCapabilitiesChanged(
                        Network network,
                        NetworkCapabilities caps) {
                    boolean validated = caps != null
                            && caps.hasCapability(NetworkCapabilities
                                    .NET_CAPABILITY_INTERNET)
                            && caps.hasCapability(NetworkCapabilities
                                    .NET_CAPABILITY_VALIDATED)
                            && !caps.hasCapability(NetworkCapabilities
                                    .NET_CAPABILITY_CAPTIVE_PORTAL);
                    if (lastValidated != null
                            && lastValidated == validated) return;
                    boolean first = lastValidated == null;
                    lastValidated = validated;
                    if (first) return;
                    handler.post(new Runnable() {
                        @Override public void run() {
                            RegionChecker.clearNetworkBackoff();
                            triggerCheck(true);
                        }
                    });
                }
                @Override public void onLost(Network network) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            triggerCheck(fastMode);
                        }
                    }, 3000);
                }
            };
            try {
                cm.registerDefaultNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
        }

        // 解锁屏幕立即重检(常见场景:解锁后马上打开 Muse);
        // USER_UNLOCKED:direct boot 启动时等解锁后再检测。
        // v13 息屏/亮屏:SCREEN_OFF 只能动态注册接收;
        // 息屏即强停目标(不弹警告页/不发高优先级通知,静默留痕),
        // 同时退出前台加密监测省电;亮屏/解锁清本次息屏标记,
        // 解锁后已有复检照常,结论非绿打开仍被拦截。
        unlockReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                KeepAlive.heartbeat(context, "service");
                String action = intent != null
                        ? intent.getAction() : null;
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    boolean done = TargetStopper.stopAllOnScreenOff(
                            context, "常驻服务监听息屏", true);
                    setTargetForeground(false);
                    if (done) {
                        updateResident(RegionChecker.prefs(context)
                                .getString(RegionChecker.KEY_STATE_TEXT,
                                        "🟡 正在检测当前出口…")
                                + "\n🌙 息屏已自动关闭 Muse");
                    }
                    return;
                }
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    TargetStopper.clearScreenOffHandled(context);
                    return;
                }
                TargetStopper.clearScreenOffHandled(context);
                triggerCheck(false);
            }
        };
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(Intent.ACTION_USER_UNLOCKED);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            // v20 显式标志:均为系统受保护广播,NOT_EXPORTED
            // 不影响接收,杜绝其他应用伪造投递
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(unlockReceiver, filter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(unlockReceiver, filter);
            }
        } catch (Exception ignored) {
        }
    }

    private void unregisterListeners() {
        if (networkCallback != null) {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try { cm.unregisterNetworkCallback(networkCallback); }
                catch (Exception ignored) {}
            }
            networkCallback = null;
        }
        if (unlockReceiver != null) {
            try { unregisterReceiver(unlockReceiver); }
            catch (Exception ignored) {}
            unlockReceiver = null;
        }
    }

    /**
     * 任务被划掉(最近任务里滑掉):小米等系统可能连带杀进程。
     * 安排 1 分钟后 job + 闹钟兜底拉起;强行停止则无任何手段可自启。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (KeepAlive.serviceEnabled(this)) {
            KeepAlive.scheduleOneShotJob(this, 60L * 1000L);
            KeepAlive.scheduleAlarm(this, 60L * 1000L);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_REREGISTER.equals(intent.getAction())) {
            registerListeners();
            KeepAlive.heartbeat(this, "repair");
            triggerCheck(true);
        } else if (intent != null
                && ACTION_CHECK.equals(intent.getAction())) {
            triggerCheck(false);
        } else {
            handler.removeCallbacks(periodic);
            handler.post(periodic);
        }
        return START_STICKY;
    }

    /**
     * v22 FGS 超时优雅停机:系统要求超时后数秒内 stopSelf,否则
     * 进程被杀。当前 specialUse 不在 Android 15 的 6 小时配额
     * (dataSync/mediaProcessing)内,但 target/OEM 规则变化时
     * 这里兜底:记心跳、排 job+闹钟兜底检测、通知用户,不立即
     * 重启前台服务硬顶配额。Android 15 的 onTimeout(startId,type)
     * 默认转发到本方法。
     */
    @Override
    public void onTimeout(int startId) {
        KeepAlive.heartbeat(this, "fgs_timeout");
        if (KeepAlive.serviceEnabled(this)) {
            KeepAlive.scheduleOneShotJob(this, 15L * 60L * 1000L);
            KeepAlive.scheduleAlarm(this, 10L * 60L * 1000L);
            Notifications.alertKeepAlive(this,
                    "⚠️ 常驻服务被系统超时停止",
                    "前台服务运行配额到期,已优雅停止并排兜底检测;"
                            + "打开一次本应用可立即恢复常驻。");
        }
        running = false;
        fastMode = false;
        handler.removeCallbacks(periodic);
        handler.removeCallbacks(heartbeatTask);
        unregisterListeners();
        try { stopForeground(STOP_FOREGROUND_REMOVE); }
        catch (Exception ignored) {}
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        running = false;
        fastMode = false;
        if (instance == this) instance = null;
        handler.removeCallbacks(periodic);
        handler.removeCallbacks(heartbeatTask);
        unregisterListeners();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 防抖 10 秒(force 除外);全局单飞在 RegionChecker 内合并。 */
    private void triggerCheck(boolean force) {
        if (!running) return;
        // 去抖/已有检测导致提前返回前,也用已保存结论补查缓存引导。
        CacheGuide.onMonitoringTick(this);
        if (!userUnlocked()) return; // 等 USER_UNLOCKED 广播再检
        KeepAlive.heartbeat(this, "service");
        long now = System.currentTimeMillis();
        if (!force && now - lastTriggerMs < 10000) return;
        // 已有检测在跑就不重复排队(快速模式下防回调堆积);
        // 那次检测的结论会经 onExternalResult 同步到常驻通知,
        // 转非绿也会立即走强停逻辑
        if (RegionChecker.isChecking()) return;
        lastTriggerMs = now;
        RegionChecker.asyncCheck(this, force,
                new RegionChecker.Callback() {
                    @Override
                    public void onResult(RegionChecker.Result r, int oldState) {
                        updateResident(r.residentText());
                    }
                });
    }

    /** v20 快速模式 tick:轻量探测/到期全量由 RegionChecker 决策。 */
    private void triggerFastTick() {
        if (!running) return;
        CacheGuide.onMonitoringTick(this);
        if (!userUnlocked()) return;
        KeepAlive.heartbeat(this, "service");
        long now = System.currentTimeMillis();
        if (now - lastTriggerMs < 10000) return;
        if (RegionChecker.isChecking()) return;
        lastTriggerMs = now;
        RegionChecker.asyncFastTick(this,
                new RegionChecker.Callback() {
                    @Override
                    public void onResult(RegionChecker.Result r,
                                         int oldState) {
                        updateResident(r.residentText());
                    }
                });
    }

    /** v15 模式切换后刷新常驻通知(显示不提醒标注)。 */
    public static void refreshResident(Context ctx) {
        RegionCheckService s = instance;
        if (s != null && s.running) {
            s.updateResident(RegionChecker.prefs(ctx).getString(
                    RegionChecker.KEY_STATE_TEXT,
                    "🟡 正在检测当前出口…"));
        }
    }

    private void updateResident(String text) {
        if (NetAccess.monitorOnly(this)) {
            text = text + "\n🔕 Muse 联网已关,不提醒(拦截/强停照常)";
        }
        if (fastMode) {
            text = text + "\n⚡ 前台加密监测中(30 秒轻量探测,5 分钟全量)";
        }
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(Notifications.ID_RESIDENT,
                    Notifications.residentNotification(this, text));
        }
    }
}
