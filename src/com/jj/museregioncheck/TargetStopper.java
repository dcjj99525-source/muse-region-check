package com.jj.museregioncheck;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * v9 状态异常自动停止目标应用(jj 要求:状态有问题直接退出,不是只提醒)。
 *
 * 手段分层(无 root 能做到的上限):
 * a. ActivityManager.killBackgroundProcesses(pkg):杀后台进程,
 *    需普通权限 KILL_BACKGROUND_PROCESSES。
 * b. 目标在前台时 killBackgroundProcesses 杀不掉,先由无障碍服务
 *    performGlobalAction(HOME) 把它弹回桌面使其退后台,延时后再杀。
 * c. 最近任务手势上滑卡片:不做。canRetrieveWindowContent=false
 *    时无法定位哪张卡片是目标应用,卡片顺序/位置随 ROM 与锁定状态
 *    变化,盲滑可能误杀其他应用(甚至本应用)。可靠性不足,放弃。
 * d. 兜底:停止通知的点击动作打开目标应用信息页,方便手动强停。
 *
 * 能力边界(如实):这不是系统级 force-stop——清不了登录数据、
 * 不改变应用的 stopped 状态,应用可被重新打开(但打开会被无障碍
 * 拦截并再次停止)。真 force-stop/清除数据需 root,或扩大无障碍
 * 读屏权限自动点击设置页,jj 已选不扩读屏权限。
 * killBackgroundProcesses 无返回值,现代 Android 也查不到其他应用
 * 进程存活与否,因此只能记录「已发出停止指令」,无法确认结果。
 */
public final class TargetStopper {

    private static final long KILL_DELAY_MS = 900;
    private static final long RETRY_BACKOFF_MS = 300000L;
    // 同一异常场景每 5 分钟可补停一次(进程复活兜底),转绿重置
    private static final String KEY_STOP_ATTEMPTED = "stop_attempted_targets";
    private static final String KEY_STOP_FAILED = "stop_failed_targets";
    private static final String KEY_STOP_BACKOFF = "stop_backoff_until_ms";
    private static final String KEY_STOP_ATTEMPTS = "stop_attempt_count";
    private static final String KEY_STOP_SCENE = "stop_scene_key";
    private static final String KEY_STOP_STATUS = "last_stop_status";

    private TargetStopper() {}

    public static boolean enabled(Context ctx) {
        return RegionChecker.prefs(ctx)
                .getBoolean(RegionChecker.KEY_FORCE_STOP_TARGETS, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        RegionChecker.prefs(ctx).edit()
                .putBoolean(RegionChecker.KEY_FORCE_STOP_TARGETS, on)
                .apply();
        if (!on) {
            // 关闭后清掉本轮异常的已执行标记,重新开启时可立即执行
            resetStopTracking(ctx);
        }
    }

    public static String labelFor(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) {
                return label.toString();
            }
        } catch (Exception ignored) {
        }
        return pkg;
    }

    /**
     * 检测结论落盘后调用:绿灯重置防抖标记;红/黄(拦截级)且开关开
     * 且本轮异常尚未执行过 → 停止全部拦截目标并通知。
     * 差旅模式锁定偏离只通知时结论为绿,不会走到这里;
     * 软过期放行时结论为绿,同样不强停。
     */
    public static synchronized void onCheckResult(Context ctx,
                                                   RegionChecker.Result r) {
        if (r.state == RegionChecker.STATE_GREEN) {
            resetStopTracking(ctx);
            return;
        }
        if (!enabled(ctx)) return;
        // v15 仅监测模式:不强停,且不置已执行标记,
        // 切回提醒模式时本轮异常仍会触发强停
        if (NetAccess.monitorOnly(ctx)) return;
        // 是否补停由 stopAll 的 5 分钟退避时间戳决定
        String reason = r.state == RegionChecker.STATE_RED
                ? "红灯:不支持区域/偏离锁定国家"
                : "黄灯:无法确认区域安全";
        stopAll(ctx, reason, true);
    }

    /**
     * 无障碍拦截到目标打开时调用:该目标刚被弹回桌面,延时杀其后台
     * 进程,防止它留在后台保持登录会话。每次拦截都执行(用户重新
     * 打开会复活进程),但不重复发通知——拦截通知已由调用方发出。
     */
    public static void stopOneAfterBlock(Context ctx, String pkg) {
        if (!enabled(ctx)) return;
        if (NetAccess.monitorOnly(ctx)) return; // v15 仅监测不强停
        scheduleKill(ctx, pkg);
        RegionChecker.recordBlock(ctx,
                "状态异常强停:已发出停止指令(killBackgroundProcesses)",
                pkg);
    }

    /** 开关刚开启且当前已是异常状态时,立即执行一次。 */
    public static void stopNowIfAbnormal(Context ctx) {
        if (!enabled(ctx)) return;
        if (NetAccess.monitorOnly(ctx)) return; // v15 仅监测不强停
        if (RegionChecker.effectiveState(ctx)
                == RegionChecker.STATE_GREEN) {
            return;
        }
        RegionChecker.prefs(ctx).edit()
                .putBoolean(RegionChecker.KEY_FORCE_STOP_DONE, false)
                .apply();
        stopAll(ctx, "手动开启强停开关时状态已异常", true);
    }

    /**
     * v13 息屏自动关闭 Muse(jj 要求):息屏即对全部拦截目标强停,
     * 与区域结论无关(差旅模式下照常执行),不弹警告页、不发高优先级
     * 通知(息屏时打扰无意义),记拦截日志 + 静默通知留痕。
     * 不触碰 KEY_FORCE_STOP_DONE:息屏强停不影响异常期强停去重
     * (转绿重置逻辑不变)。
     * fromBroadcast=true:常驻服务收到 ACTION_SCREEN_OFF,真实息屏
     * 转换,每次执行(3 秒内重复广播去抖);
     * fromBroadcast=false:兜底补查,同一次息屏只执行并记日志一次,
     * 之后兜底链再唤醒只静默补杀、不重复记日志/通知。
     * 返回是否执行了记日志的那一次。
     */
    public static boolean stopAllOnScreenOff(Context ctx,
                                             String source,
                                             boolean fromBroadcast) {
        if (!RegionChecker.screenOffStop(ctx)) return false;
        final Context app = ctx.getApplicationContext();
        Set<String> targets = RegionChecker.getTargets(app);
        List<String> pkgs = new ArrayList<String>();
        for (String pkg : targets) {
            if (pkg != null && pkg.length() > 0
                    && !pkg.equals(app.getPackageName())) {
                pkgs.add(pkg);
            }
        }
        if (pkgs.isEmpty()) return false;
        long now = System.currentTimeMillis();
        boolean handled = RegionChecker.prefs(app).getBoolean(
                RegionChecker.KEY_SCREEN_OFF_HANDLED, false);
        long lastMs = RegionChecker.prefs(app).getLong(
                RegionChecker.KEY_SCREEN_OFF_LAST_MS, 0);
        if (handled && !fromBroadcast) {
            // 同一次息屏已执行过:只静默补杀(防进程自启复活),
            // 不重复记日志/发通知
            for (String pkg : pkgs) {
                killNow(app, pkg);
                scheduleKill(app, pkg);
            }
            return false;
        }
        if (fromBroadcast && handled && now - lastMs < 3000) {
            return false; // 重复息屏广播去抖
        }
        RegionChecker.prefs(app).edit()
                .putBoolean(RegionChecker.KEY_SCREEN_OFF_HANDLED, true)
                .putLong(RegionChecker.KEY_SCREEN_OFF_LAST_MS, now)
                .apply();
        StringBuilder names = new StringBuilder();
        for (String pkg : pkgs) {
            if (names.length() > 0) names.append("、");
            names.append(labelFor(app, pkg));
            // 息屏后 CPU 可能很快休眠,延时任务会被推迟到下次唤醒,
            // 所以先立即杀一刀,再延时补杀(进程退后台后更易杀掉)
            killNow(app, pkg);
            scheduleKill(app, pkg);
            RegionChecker.recordBlock(app,
                    "息屏自动关闭:已发出停止指令"
                            + "(killBackgroundProcesses+延时补杀,"
                            + source + ")",
                    pkg);
        }
        Notifications.silentInfo(app,
                "息屏已自动关闭 " + names,
                "息屏时已杀其后台进程(非系统级强行停止,登录数据"
                        + "未清除)。亮屏后重新打开仍走实时检查,"
                        + "绿灯才放行。");
        return true;
    }

    /** 亮屏/解锁/观察到屏幕亮着时清除本次息屏已执行标记。 */
    public static void clearScreenOffHandled(Context ctx) {
        if (RegionChecker.prefs(ctx).getBoolean(
                RegionChecker.KEY_SCREEN_OFF_HANDLED, false)) {
            RegionChecker.prefs(ctx).edit()
                    .putBoolean(RegionChecker.KEY_SCREEN_OFF_HANDLED,
                            false)
                    .apply();
        }
    }

    /**
     * v13 兜底补查:常驻服务未运行时,靠 job/闹钟/无障碍锚点等
     * 兜底链唤醒后补查屏幕状态——屏幕亮着只清标记;息屏中则
     * 补执行一次息屏关闭(同一次息屏不重复记日志)。
     */
    public static void checkScreenStateFallback(Context ctx,
                                                String source) {
        try {
            PowerManager pm = (PowerManager)
                    ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (pm.isInteractive()) {
                clearScreenOffHandled(ctx);
            } else {
                stopAllOnScreenOff(ctx, source, false);
            }
        } catch (Exception ignored) {
        }
    }

    private static synchronized void stopAll(Context ctx, String reason,
                                              boolean notify) {
        final Context app = ctx.getApplicationContext();
        Set<String> targets = RegionChecker.getTargets(app);
        List<String> pkgs = new ArrayList<String>();
        for (String pkg : targets) {
            if (pkg != null && pkg.length() > 0
                    && !pkg.equals(app.getPackageName())) {
                pkgs.add(pkg);
            }
        }
        if (pkgs.isEmpty()) return;
        Collections.sort(pkgs);

        SharedPreferences p = RegionChecker.prefs(app);
        String scene = reason + "\n" + pkgs.toString();
        boolean sameScene = scene.equals(p.getString(KEY_STOP_SCENE, ""));
        int attempts = sameScene ? p.getInt(KEY_STOP_ATTEMPTS, 0) : 0;
        long backoffUntil = sameScene ? p.getLong(KEY_STOP_BACKOFF, 0) : 0;
        Set<String> attempted = sameScene
                ? new HashSet<String>(p.getStringSet(KEY_STOP_ATTEMPTED,
                        Collections.<String>emptySet()))
                : new HashSet<String>();
        Set<String> failed = sameScene
                ? new HashSet<String>(p.getStringSet(KEY_STOP_FAILED,
                        Collections.<String>emptySet()))
                : new HashSet<String>();
        long now = System.currentTimeMillis();
        if (attempts >= 1 && now < backoffUntil) {
            return; // 距上次强停不足 5 分钟,不重复执行
        }
        // killBackgroundProcesses 无返回值,无法验证成败:
        // 异常持续时每 5 分钟对全部目标补停一次(进程复活兜底),
        // 只记日志、不重复发高优先级通知;转绿重置。
        List<String> pending = new ArrayList<String>(pkgs);
        Collections.sort(pending);
        boolean firstAttempt = attempts == 0;
        attempted.addAll(pending);
        failed.removeAll(pending);
        attempts++;
        p.edit().putBoolean(RegionChecker.KEY_FORCE_STOP_DONE, true)
                .putStringSet(KEY_STOP_ATTEMPTED, attempted)
                .putStringSet(KEY_STOP_FAILED, failed)
                .putInt(KEY_STOP_ATTEMPTS, attempts)
                .putLong(KEY_STOP_BACKOFF, now + RETRY_BACKOFF_MS)
                .putString(KEY_STOP_SCENE, scene)
                .putString(KEY_STOP_STATUS, "attempted")
                .apply();

        // b. 目标正在前台:先弹回桌面使其退后台,否则杀不掉
        boolean ejected = MuseAccessibilityService
                .ejectForegroundTarget(app, pkgs);

        StringBuilder names = new StringBuilder();
        for (String pkg : pending) {
            if (names.length() > 0) names.append("、");
            names.append(labelFor(app, pkg));
            scheduleKillTracked(app, pkg);
            RegionChecker.recordBlock(app,
                    "状态异常强停:" + reason
                            + (firstAttempt ? "" : ",异常持续补停")
                            + ",已发出停止指令"
                            + "(killBackgroundProcesses"
                            + (ejected ? ",前台已弹回桌面" : "") + ")",
                    pkg);
        }
        if (notify && firstAttempt) {
            Notifications.alertWithAppDetails(app,
                    "状态异常，已停止 " + names + " 应用",
                    reason + "。已杀其后台进程(非系统级强行停止,"
                            + "登录数据未清除;重新打开仍会被拦截)。"
                            + "点此通知可打开应用信息页手动强行停止。"
                            + "换到合规网络、检测变绿后再打开。",
                    pending.get(0));
        }
    }

    private static void resetStopTracking(Context ctx) {
        SharedPreferences p = RegionChecker.prefs(ctx);
        if (!p.getBoolean(RegionChecker.KEY_FORCE_STOP_DONE, false)
                && !p.contains(KEY_STOP_SCENE)) {
            return;
        }
        p.edit().putBoolean(RegionChecker.KEY_FORCE_STOP_DONE, false)
                .remove(KEY_STOP_ATTEMPTED).remove(KEY_STOP_FAILED)
                .remove(KEY_STOP_BACKOFF).remove(KEY_STOP_ATTEMPTS)
                .remove(KEY_STOP_SCENE).remove(KEY_STOP_STATUS)
                .apply();
    }

    private static synchronized void markKillResult(Context ctx, String pkg,
                                                     boolean success) {
        SharedPreferences p = RegionChecker.prefs(ctx);
        Set<String> failed = new HashSet<String>(p.getStringSet(
                KEY_STOP_FAILED, Collections.<String>emptySet()));
        if (success) failed.remove(pkg);
        else failed.add(pkg);
        // 不动 KEY_STOP_BACKOFF:补停节奏只由 stopAll 的
        // 5 分钟时间戳控制,kill 成败无法验证。
        p.edit().putStringSet(KEY_STOP_FAILED, failed)
                .putString(KEY_STOP_STATUS,
                        failed.isEmpty() ? "stopped" : "failed")
                .apply();
    }

    private static void scheduleKill(Context ctx, final String pkg) {
        scheduleKillInternal(ctx, pkg, false);
    }

    private static boolean scheduleKillTracked(Context ctx, final String pkg) {
        return scheduleKillInternal(ctx, pkg, true);
    }

    private static boolean scheduleKillInternal(Context ctx, final String pkg,
                                                 final boolean track) {
        final Context app = ctx.getApplicationContext();
        try {
            boolean posted = new Handler(Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override public void run() {
                            boolean success = killNow(app, pkg);
                            if (track) markKillResult(app, pkg, success);
                            try {
                                // 再补一刀:部分应用被杀后会短暂自启后台进程
                                boolean again = new Handler(Looper.getMainLooper())
                                        .postDelayed(new Runnable() {
                                            @Override public void run() {
                                                boolean second = killNow(app, pkg);
                                                if (track) {
                                                    markKillResult(app, pkg, second);
                                                }
                                            }
                                        }, 4000);
                                if (!again && track) {
                                    markKillResult(app, pkg, false);
                                }
                            } catch (Exception error) {
                                if (track) markKillResult(app, pkg, false);
                            }
                        }
                    }, KILL_DELAY_MS);
            if (!posted && track) markKillResult(app, pkg, false);
            return posted;
        } catch (Exception error) {
            if (track) markKillResult(app, pkg, false);
            return false;
        }
    }

    private static boolean killNow(Context ctx, String pkg) {
        try {
            ActivityManager am = (ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            am.killBackgroundProcesses(pkg);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
