package com.jj.museregioncheck;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** 通知渠道:常驻低重要性 / 警告高重要性 / 恢复普通重要性,分开避免被吞。 */
public final class Notifications {

    public static final String CHANNEL_RESIDENT = "resident";
    public static final String CHANNEL_ALERT = "alert";
    public static final String CHANNEL_INFO = "info";
    public static final int ID_RESIDENT = 1001;
    public static final int ID_ALERT = 1002;
    public static final int ID_INFO = 1003;
    /** v13 息屏自动关闭的静默通知(常驻低重要性渠道,不响铃不震动)。 */
    public static final int ID_SILENT = 1004;
    /** v14 异常时引导清理 Muse 缓存(独立 ID,不覆盖强停警告)。 */
    public static final int ID_CACHE_GUIDE = 1005;
    /** v22 无障碍被关/FGS 超时等保活异常(独立 ID,不覆盖区域警告)。 */
    public static final int ID_KEEPALIVE = 1006;

    private Notifications() {}

    public static void ensureChannels(Context ctx) {
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel resident = new NotificationChannel(
                CHANNEL_RESIDENT, "常驻检测",
                NotificationManager.IMPORTANCE_LOW);
        resident.setDescription("常驻显示当前区域检测结论、国家与上次检测时间");
        nm.createNotificationChannel(resident);

        NotificationChannel alert = new NotificationChannel(
                CHANNEL_ALERT, "区域警告",
                NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("检测到不支持区域或拦截目标应用时提醒");
        nm.createNotificationChannel(alert);

        NotificationChannel info = new NotificationChannel(
                CHANNEL_INFO, "区域恢复",
                NotificationManager.IMPORTANCE_DEFAULT);
        info.setDescription("区域恢复正常时提醒");
        nm.createNotificationChannel(info);
    }

    /**
     * v7:返回被关闭(重要性 NONE)的通知渠道名列表;空=全部开启。
     * 渠道被关时常驻/警告通知不可见,是保活常见坑。
     */
    public static java.util.List<String> disabledChannels(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return out;
        if (!nm.areNotificationsEnabled()) {
            out.add("应用通知总开关");
            return out;
        }
        String[][] channels = {
            {CHANNEL_RESIDENT, "常驻检测"},
            {CHANNEL_ALERT, "区域警告"},
            {CHANNEL_INFO, "区域恢复"},
        };
        for (String[] c : channels) {
            NotificationChannel ch = nm.getNotificationChannel(c[0]);
            if (ch != null && ch.getImportance()
                    == NotificationManager.IMPORTANCE_NONE) {
                out.add(c[1]);
            }
        }
        return out;
    }

    /** 第一个被关渠道的 ID,供跳转渠道设置;无则空。 */
    public static String firstDisabledChannelId(Context ctx) {
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return "";
        for (String id : new String[]{CHANNEL_ALERT, CHANNEL_RESIDENT,
                CHANNEL_INFO}) {
            NotificationChannel ch = nm.getNotificationChannel(id);
            if (ch != null && ch.getImportance()
                    == NotificationManager.IMPORTANCE_NONE) {
                return id;
            }
        }
        return "";
    }

    private static PendingIntent openAppIntent(Context ctx, boolean warning) {
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (warning) intent.putExtra(MainActivity.EXTRA_WARNING, true);
        return PendingIntent.getActivity(ctx, warning ? 2 : 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public static Notification residentNotification(Context ctx, String text) {
        ensureChannels(ctx);
        return new Notification.Builder(ctx, CHANNEL_RESIDENT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Muse 登录区域确认 · 常驻检测中")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, false))
                .setOngoing(true)
                .build();
    }

    /** 高优先级警告(变红 / 拦截 / 状态过期)。 */
    public static void alert(Context ctx, String title, String text) {
        ensureChannels(ctx);
        Notification n = new Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, true))
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_ALERT, n);
    }

    /**
     * v9 高优先级警告,点击打开目标应用信息页(兜底手动强行停止);
     * 应用信息页打不开时退回打开本应用警告页。
     */
    public static void alertWithAppDetails(Context ctx, String title,
                                           String text, String pkg) {
        ensureChannels(ctx);
        PendingIntent pi;
        try {
            Intent intent = new Intent(
                    android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(android.net.Uri.parse("package:" + pkg));
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            pi = PendingIntent.getActivity(ctx, 3, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
        } catch (Exception e) {
            pi = openAppIntent(ctx, true);
        }
        Notification n = new Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_ALERT, n);
    }

    /**
     * v14 异常时引导清理 Muse 缓存:正文含清理步骤,通知本体与
     * 「去清理缓存」动作按钮都直达 Muse 应用信息页
     * (ACTION_APPLICATION_DETAILS_SETTINGS),由用户手动点
     * 「存储和缓存 → 清除缓存」;应用信息页打不开时退回本应用
     * 警告页。无 root 无法自动清其他应用缓存,只做引导。
     */
    public static void alertCacheGuide(Context ctx, String title,
                                       String text, String pkg) {
        ensureChannels(ctx);
        PendingIntent pi;
        try {
            Intent intent = new Intent(
                    android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(android.net.Uri.parse("package:" + pkg));
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            pi = PendingIntent.getActivity(ctx, 4, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
        } catch (Exception e) {
            pi = openAppIntent(ctx, true);
        }
        Notification n = new Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_delete,
                        "去清理缓存", pi).build())
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_CACHE_GUIDE, n);
    }

    /**
     * v13 静默通知:走常驻低重要性渠道,不响铃、不震动、不弹横幅,
     * 亮屏后在通知栏能看到即可(同 ID 覆盖,不堆积)。
     */
    public static void silentInfo(Context ctx, String title,
                                  String text) {
        ensureChannels(ctx);
        Notification n = new Notification.Builder(ctx, CHANNEL_RESIDENT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, false))
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_SILENT, n);
    }

    /** v22 保活异常高优先级警告(无障碍被关/FGS 超时),点击回本应用。 */
    public static void alertKeepAlive(Context ctx, String title,
                                      String text) {
        ensureChannels(ctx);
        Notification n = new Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, true))
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_KEEPALIVE, n);
    }

    /** 普通通知(恢复绿)。 */
    public static void info(Context ctx, String title, String text) {
        ensureChannels(ctx);
        Notification n = new Notification.Builder(ctx, CHANNEL_INFO)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent(ctx, false))
                .setAutoCancel(true)
                .build();
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ID_INFO, n);
    }
}
