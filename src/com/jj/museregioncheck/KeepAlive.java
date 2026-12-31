package com.jj.museregioncheck;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 保活兜底 v5(正规手段,借鉴样本「李跳跳」的无障碍锚点思路 + 常规最佳实践):
 * - JobScheduler 周期 job(15 分钟,持久化):前台服务被杀后仍能周期检测,
 *   并尝试拉起前台服务;拉不起(后台启动限制)就直接在 job 里检测+通知。
 * - AlarmManager 非精确闹钟(10 分钟,setAndAllowWhileIdle):第二条兜底链,
 *   每次触发后自动续排;不需要精确闹钟权限。
 * - 心跳时间戳存 deviceProtectedStorage:解锁前(direct boot)也能读写,
 *   主界面据此判断常驻是否被杀。
 * 注意:用户强行停止(force-stop)后,系统会取消 job/闹钟且不投递任何广播,
 * 任何正规手段都无法自启,必须手动打开一次应用——这是 Android 的设计。
 */
public final class KeepAlive {

    public static final String KEY_HEARTBEAT_MS = "heartbeat_ms";
    public static final String KEY_HEARTBEAT_SRC = "heartbeat_src";
    public static final String KEY_ENABLED_DP = "service_enabled_dp";
    private static final String KEY_FGS_STARTED_MS = "fgs_started_ms";
    private static final String KEY_ACCESSIBILITY_ALERTED =
            "accessibility_alerted";

    private static final int JOB_ID_PERIODIC = 1001;
    private static final int JOB_ID_ONESHOT = 1002;
    private static final int ALARM_REQUEST = 2001;
    private static final long ALARM_INTERVAL_MS = 10L * 60L * 1000L;
    private static final long JOB_PERIOD_MS = 15L * 60L * 1000L;

    private KeepAlive() {}

    /** deviceProtectedStorage:开机未解锁也能用。 */
    public static SharedPreferences dpPrefs(Context ctx) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        return dp.getSharedPreferences("keepalive", Context.MODE_PRIVATE);
    }

    /** 设备用户是否已解锁(direct boot 期间为 false)。 */
    public static boolean userUnlocked(Context ctx) {
        try {
            UserManager um = (UserManager)
                    ctx.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean serviceEnabled(Context ctx) {
        // v22:未解锁时不碰凭据加密存储,只读 deviceProtectedStorage
        // 的镜像开关,避免 direct boot 读 prefs 异常/误判。
        if (userUnlocked(ctx)) {
            try {
                if (RegionChecker.prefs(ctx).getBoolean(
                        RegionChecker.KEY_SERVICE_ENABLED, false)) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return dpPrefs(ctx).getBoolean(KEY_ENABLED_DP, false);
    }

    // ---------- v22 保活自检闭环:退出原因 + 待机分桶 ----------

    /** 待机分桶(API 28+,查自己无需使用情况访问权限);-1=未知。 */
    public static int standbyBucket(Context ctx) {
        if (Build.VERSION.SDK_INT < 28) return -1;
        try {
            android.app.usage.UsageStatsManager usm =
                    (android.app.usage.UsageStatsManager)
                            ctx.getSystemService(
                                    Context.USAGE_STATS_SERVICE);
            return usm == null ? -1 : usm.getAppStandbyBucket();
        } catch (Exception e) {
            return -1;
        }
    }

    /** 0 绿 1 黄 2 红:RARE 起后台 job/闹钟被明显延迟,RESTRICTED 最严。 */
    public static int standbyLevel(Context ctx) {
        int b = standbyBucket(ctx);
        if (b < 0) return 1;
        if (b >= 45) return 2;       // RESTRICTED / NEVER
        if (b >= 40) return 1;       // RARE
        return 0;                    // ACTIVE/WORKING_SET/FREQUENT
    }

    public static String standbyText(Context ctx) {
        int b = standbyBucket(ctx);
        String name;
        switch (b) {
            case 10: name = "ACTIVE(活跃)"; break;
            case 20: name = "WORKING_SET(常用)"; break;
            case 30: name = "FREQUENT(较常用)"; break;
            case 40: name = "RARE(很少用,后台任务会被延迟)"; break;
            case 45: name = "RESTRICTED(受限,后台几乎不跑)"; break;
            case 50: name = "NEVER(从未使用)"; break;
            default: name = b < 0 ? "未知(系统不支持或读不到)"
                    : "分桶 " + b; break;
        }
        String text = "待机分桶:" + name;
        if (b >= 40) {
            text += "——打开一次本应用、加入电池白名单、"
                    + "HyperOS 省电设无限制可改善";
        }
        return text;
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case 1: return "正常退出(EXIT_SELF)";
            case 2: return "被信号杀死(SIGNALED,多为系统/HyperOS 清理)";
            case 3: return "低内存被杀(LOW_MEMORY)";
            case 4: return "崩溃(CRASH)";
            case 5: return "原生崩溃(CRASH_NATIVE)";
            case 6: return "无响应(ANR)";
            case 7: return "初始化失败";
            case 8: return "权限变更被杀";
            case 9: return "资源用量超限被杀";
            case 10: return "用户请求停止(USER_REQUESTED,如划掉/清理)";
            case 11: return "用户强行停止(USER_STOPPED,强停后无法自启)";
            case 12: return "依赖进程死亡";
            case 14: return "冻结(FREEZER,后台被冻结)";
            case 15: return "应用包状态变更";
            case 16: return "应用升级替换(PACKAGE_UPDATED,正常)";
            default: return "其他/未知(" + reason + ")";
        }
    }

    private static String exitAdvice(int reason) {
        switch (reason) {
            case 2: case 3: case 14:
                return "检查自启动/省电无限制/锁定后台任务";
            case 10:
                return "不要划掉本应用,或在最近任务里锁定它";
            case 11:
                return "强行停止后必须手动打开一次才能恢复";
            case 4: case 5: case 6: case 7:
                return "疑似应用自身问题,复制自检结果排查";
            case 9:
                return "检查是否被系统限制后台资源";
            default:
                return "";
        }
    }

    /** 最近一次进程退出原因(API 30+);无记录/不支持如实标注。 */
    public static String lastExitText(Context ctx) {
        if (Build.VERSION.SDK_INT < 30) {
            return "上次退出原因:系统不支持查询(Android 11 以下)";
        }
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(
                            Context.ACTIVITY_SERVICE);
            if (am == null) return "上次退出原因:读不到";
            List<android.app.ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(
                            ctx.getPackageName(), 0, 5);
            if (list == null || list.isEmpty()) {
                return "上次退出原因:无记录(近期未被杀)";
            }
            android.app.ApplicationExitInfo info = list.get(0);
            String when = new SimpleDateFormat("MM-dd HH:mm",
                    Locale.CHINA).format(new Date(info.getTimestamp()));
            String advice = exitAdvice(info.getReason());
            return "上次退出:" + when + " "
                    + exitReasonName(info.getReason())
                    + (advice.length() > 0 ? "——" + advice : "");
        } catch (Exception e) {
            return "上次退出原因:读不到";
        }
    }

    /** 0 绿 1 黄 2 红:24 小时内被杀/强停/崩溃标红,良性退出标绿。 */
    public static int lastExitLevel(Context ctx) {
        if (Build.VERSION.SDK_INT < 30) return 1;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(
                            Context.ACTIVITY_SERVICE);
            if (am == null) return 1;
            List<android.app.ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(
                            ctx.getPackageName(), 0, 5);
            if (list == null || list.isEmpty()) return 0;
            android.app.ApplicationExitInfo info = list.get(0);
            int reason = info.getReason();
            if (reason == 1 || reason == 15 || reason == 16) return 0;
            long ageMs = System.currentTimeMillis()
                    - info.getTimestamp();
            if (ageMs > 7L * 24 * 3600 * 1000) return 1;
            if (ageMs <= 24L * 3600 * 1000) return 2;
            return 1;
        } catch (Exception e) {
            return 1;
        }
    }

    // ---------- v22 FGS 运行时长(配额感知) ----------

    public static void recordFgsStart(Context ctx) {
        dpPrefs(ctx).edit().putLong(KEY_FGS_STARTED_MS,
                System.currentTimeMillis()).apply();
    }

    public static String fgsUptimeText(Context ctx) {
        long started = dpPrefs(ctx).getLong(KEY_FGS_STARTED_MS, 0);
        if (started <= 0) return "常驻运行时长:无记录";
        long mins = (System.currentTimeMillis() - started) / 60000L;
        if (mins < 60) return "常驻运行时长:" + mins + " 分钟";
        return "常驻运行时长:" + (mins / 60) + " 小时 "
                + (mins % 60) + " 分钟";
    }

    // ---------- v22 无障碍被关守卫 ----------

    public static boolean accessibilityEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            ComponentName mine = new ComponentName(ctx,
                    MuseAccessibilityService.class);
            for (String part : enabled.split(":")) {
                if (mine.equals(
                        ComponentName.unflattenFromString(part))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * 常驻开启但无障碍被关(拦截失效)时高优先级通知一次,
     * 重新开启后清标记;常驻关闭时不打扰。fail-closed 提醒,
     * 不自动改任何系统设置。
     */
    public static void checkAccessibilityGuard(Context ctx) {
        try {
            if (!userUnlocked(ctx)) return;
            if (accessibilityEnabled(ctx)) {
                if (dpPrefs(ctx).getBoolean(
                        KEY_ACCESSIBILITY_ALERTED, false)) {
                    dpPrefs(ctx).edit().putBoolean(
                            KEY_ACCESSIBILITY_ALERTED, false).apply();
                }
                return;
            }
            if (!serviceEnabled(ctx)) return;
            if (dpPrefs(ctx).getBoolean(
                    KEY_ACCESSIBILITY_ALERTED, false)) return;
            dpPrefs(ctx).edit().putBoolean(
                    KEY_ACCESSIBILITY_ALERTED, true).apply();
            Notifications.alertKeepAlive(ctx,
                    "⚠️ 无障碍拦截已关闭",
                    "「Muse 区域拦截」无障碍服务未开启,打开 Muse "
                            + "将不再被拦截。点开本应用,按引导重新开启"
                            + "(侧载应用开关灰色时先去应用信息→右上角"
                            + "⋮→允许受限制的设置)。");
        } catch (Exception ignored) {
        }
    }

    public static void setServiceEnabled(Context ctx, boolean enabled) {
        RegionChecker.prefs(ctx).edit()
                .putBoolean(RegionChecker.KEY_SERVICE_ENABLED, enabled)
                .apply();
        dpPrefs(ctx).edit().putBoolean(KEY_ENABLED_DP, enabled).apply();
        if (enabled) {
            scheduleAll(ctx);
        } else {
            cancelAll(ctx);
        }
    }

    public static void heartbeat(Context ctx, String source) {
        dpPrefs(ctx).edit()
                .putLong(KEY_HEARTBEAT_MS, System.currentTimeMillis())
                .putString(KEY_HEARTBEAT_SRC, source)
                .apply();
    }

    public static long lastHeartbeatMs(Context ctx) {
        return dpPrefs(ctx).getLong(KEY_HEARTBEAT_MS, 0);
    }

    public static String lastHeartbeatSource(Context ctx) {
        return dpPrefs(ctx).getString(KEY_HEARTBEAT_SRC, "");
    }

    public static void scheduleAll(Context ctx) {
        scheduleJob(ctx);
        scheduleAlarm(ctx, ALARM_INTERVAL_MS);
    }

    public static void cancelAll(Context ctx) {
        JobScheduler js = (JobScheduler)
                ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) {
            js.cancel(JOB_ID_PERIODIC);
            js.cancel(JOB_ID_ONESHOT);
        }
        AlarmManager am = (AlarmManager)
                ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(alarmPendingIntent(ctx));
    }

    private static void scheduleJob(Context ctx) {
        JobScheduler js = (JobScheduler)
                ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        ComponentName component =
                new ComponentName(ctx, CheckJobService.class);
        JobInfo.Builder builder = new JobInfo.Builder(JOB_ID_PERIODIC,
                component)
                .setPeriodic(JOB_PERIOD_MS, 5L * 60L * 1000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                // 持久化:重启后 job 仍在(需要 RECEIVE_BOOT_COMPLETED,已有)
                .setPersisted(true);
        try {
            js.schedule(builder.build());
        } catch (Exception ignored) {
        }
    }

    /** 任务被划掉/服务被杀后的一次性快速拉起 job。 */
    public static void scheduleOneShotJob(Context ctx, long delayMs) {
        JobScheduler js = (JobScheduler)
                ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        ComponentName component =
                new ComponentName(ctx, CheckJobService.class);
        JobInfo job = new JobInfo.Builder(JOB_ID_ONESHOT, component)
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 5L * 60L * 1000L)
                .setPersisted(true)
                .build();
        try {
            js.schedule(job);
        } catch (Exception ignored) {
        }
    }

    private static PendingIntent alarmPendingIntent(Context ctx) {
        Intent intent = new Intent(ctx, AlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, ALARM_REQUEST, intent, flags);
    }

    public static void scheduleAlarm(Context ctx, long delayMs) {
        AlarmManager am = (AlarmManager)
                ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long triggerAt = SystemClock.elapsedRealtime() + delayMs;
        try {
            // 非精确 + Doze 下允许:不需要 SCHEDULE_EXACT_ALARM 权限
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt, alarmPendingIntent(ctx));
        } catch (Exception ignored) {
        }
    }

    /**
     * 兜底入口(job/闹钟/广播/无障碍锚点共用):常驻开着时尝试拉起前台服务;
     * 后台启动被系统拒绝时,直接做一次检测(结论照常更新+变红/恢复通知),
     * 保证「服务被杀」不等于「检测停摆」。
     */
    public static void ensureRunning(Context ctx, String source) {
        heartbeat(ctx, source);
        checkAccessibilityGuard(ctx);
        if (!serviceEnabled(ctx)) return;
        // v13 兜底补查屏幕状态:常驻服务被杀时错过息屏广播,
        // 靠 job/闹钟/无障碍锚点唤醒后补执行息屏关闭一次;
        // 屏幕亮着只清本次息屏标记
        TargetStopper.checkScreenStateFallback(ctx,
                source + "兜底补查");
        if (RegionCheckService.isRunning()) {
            Intent check = new Intent(ctx, RegionCheckService.class);
            check.setAction(RegionCheckService.ACTION_CHECK);
            try {
                ctx.startService(check);
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            Intent service = new Intent(ctx, RegionCheckService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(service);
            } else {
                ctx.startService(service);
            }
        } catch (Exception e) {
            // Android 12+ 后台启动前台服务限制等:退化为直接检测
            RegionChecker.asyncCheck(ctx, false, null);
        }
    }
}
