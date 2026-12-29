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

    public static boolean serviceEnabled(Context ctx) {
        try {
            if (RegionChecker.prefs(ctx)
                    .getBoolean(RegionChecker.KEY_SERVICE_ENABLED, false)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return dpPrefs(ctx).getBoolean(KEY_ENABLED_DP, false);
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
