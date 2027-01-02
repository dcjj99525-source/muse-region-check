package com.jj.museregioncheck;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.Settings;

import java.util.Locale;

/**
 * v14 异常网络时引导清理 Muse 缓存(jj 选定「引导清理缓存」)。
 *
 * 能力边界(如实):无 root 时,任何应用都不能自动清除其他应用的
 * 缓存/数据(系统不允许),本应用只能引导——打开 Muse 的应用
 * 信息页,由用户手动点「存储和缓存 → 清除缓存」。
 * 清缓存通常保留登录;「清除存储空间/清除数据」会掉登录,文案明确
 * 警告不要点。
 *
 * 提醒去重:区域结论红/黄(拦截级)且开关开时,同一异常期只发
 * 一次带「去清理缓存」入口的通知;转绿重置,下次异常再提醒。
 * 警告页弹窗同理,同一异常期只弹一次(与通知分开记标记)。
 * 差旅锁定偏离/软过期放行结论为绿,不会触发。
 */
public final class CacheGuide {

    private static final String[] CHROME_PKGS = {
            "com.android.chrome", "com.chrome.beta",
            "com.chrome.dev", "com.chrome.canary"};

    private CacheGuide() {}

    public static boolean enabled(Context ctx) {
        return RegionChecker.prefs(ctx)
                .getBoolean(RegionChecker.KEY_CACHE_GUIDE, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        RegionChecker.prefs(ctx).edit()
                .putBoolean(RegionChecker.KEY_CACHE_GUIDE, on)
                .apply();
        if (!on) {
            // 关闭后清掉本轮异常的已提醒标记,重新开启时可再提醒
            RegionChecker.prefs(ctx).edit()
                    .putBoolean(RegionChecker.KEY_CACHE_GUIDE_DONE,
                            false)
                    .putBoolean(
                            RegionChecker.KEY_CACHE_GUIDE_DIALOG_DONE,
                            false)
                    .apply();
        }
    }

    /**
     * 解析 Muse 应用包名:手动指定优先,其次已选拦截目标中名称
     * 含 Muse 的,再已装可启动应用中名称含 Muse 的
     * (排除本应用与 Chrome)。找不到返回 null。
     * 与 MainActivity.findMuseAppPkg 同口径,供通知/后台路径使用。
     */
    public static String resolveMusePkg(Context ctx) {
        Context app = ctx.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        String manual = RegionChecker.manualMusePkg(app);
        if (manual.length() > 0
                && !manual.equals(app.getPackageName())
                && pm.getLaunchIntentForPackage(manual) != null) {
            return manual;
        }
        for (String pkg : RegionChecker.getTargets(app)) {
            if (isMuseApp(app, pkg)) return pkg;
        }
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo info : pm.queryIntentActivities(query, 0)) {
            String pkg = info.activityInfo.packageName;
            if (isMuseApp(app, pkg)) return pkg;
        }
        return null;
    }

    private static boolean isMuseApp(Context ctx, String pkg) {
        if (pkg == null || pkg.equals(ctx.getPackageName())) {
            return false;
        }
        for (String c : CHROME_PKGS) {
            if (c.equals(pkg)) return false;
        }
        String label = TargetStopper.labelFor(ctx, pkg);
        return label.toLowerCase(Locale.US).contains("muse")
                && ctx.getPackageManager()
                        .getLaunchIntentForPackage(pkg) != null;
    }

    /** 清理步骤文案(弹窗/通知共用,含边界与防误点警告)。 */
    public static String stepsText(Context ctx, String pkg) {
        String name = pkg != null
                ? TargetStopper.labelFor(ctx, pkg) : "Muse";
        return "步骤:在「" + name + "」应用信息页点「存储和缓存」"
                + "→「清除缓存」。\n"
                + "⚠️ 不要点「清除存储空间/清除数据」——那会清除"
                + "登录状态;清缓存通常保留登录。\n"
                + "本应用无 root,无法自动清除其他应用的缓存/数据,"
                + "只能引导你手动点这一下。";
    }

    /** 打开目标应用信息页;成功返回 true。 */
    public static boolean openAppDetails(Context ctx, String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        try {
            Intent intent = new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + pkg));
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测结论落盘后调用(与 TargetStopper.onCheckResult 并列):
     * 绿灯重置提醒标记;红/黄且开关开且本轮异常尚未提醒过 →
     * 发一次带「去清理缓存」入口的通知(点击直达 Muse 应用
     * 信息页,通知正文含步骤)。
     */
    public static void onCheckResult(Context ctx, RegionChecker.Result r) {
        Context app = ctx.getApplicationContext();
        if (r.state == RegionChecker.STATE_GREEN) {
            if (RegionChecker.prefs(app).getBoolean(
                    RegionChecker.KEY_CACHE_GUIDE_DONE, false)
                    || RegionChecker.prefs(app).getBoolean(
                            RegionChecker.KEY_CACHE_GUIDE_DIALOG_DONE,
                            false)) {
                RegionChecker.prefs(app).edit()
                        .putBoolean(RegionChecker.KEY_CACHE_GUIDE_DONE,
                                false)
                        .putBoolean(
                                RegionChecker
                                        .KEY_CACHE_GUIDE_DIALOG_DONE,
                                false)
                        .apply();
            }
            return;
        }
        if (!enabled(app)) return;
        // v24 不提醒模式:不提醒清缓存(提醒类),不置标记,
        // 切回提醒模式时本轮异常仍会提醒;拦截/强停照常
        if (NetAccess.monitorOnly(app)) return;
        if (RegionChecker.prefs(app).getBoolean(
                RegionChecker.KEY_CACHE_GUIDE_DONE, false)) {
            return; // 同一异常期只提醒一次,恢复绿后重置
        }
        RegionChecker.prefs(app).edit()
                .putBoolean(RegionChecker.KEY_CACHE_GUIDE_DONE, true)
                .apply();
        String pkg = resolveMusePkg(app);
        String reason = r.state == RegionChecker.STATE_RED
                ? "红灯:不支持区域/偏离锁定国家"
                : "黄灯:无法确认区域安全";
        if (pkg != null) {
            Notifications.alertCacheGuide(app,
                    "🧹 区域异常,建议清理 Muse 缓存",
                    reason + "。异常网络可能在 Muse 里留下缓存痕迹,"
                            + "建议清一次缓存再等检测变绿。\n"
                            + stepsText(app, pkg)
                            + "\n点通知或「去清理缓存」直达应用信息页。",
                    pkg);
        } else {
            // 未识别到 Muse 应用:通知入口退回本应用警告页,
            // 引导先手动指定 Muse 应用
            Notifications.alert(app,
                    "🧹 区域异常,建议清理 Muse 缓存",
                    reason + "。未识别到 Muse 应用,请打开本应用"
                            + "点「选择 Muse 应用」手动指定后,"
                            + "再点「🧹 清理 Muse 缓存(引导)」。"
                            + "清缓存通常保留登录,不要点清除数据。");
        }
    }

    /** 服务仅凭已保存结论补查,复用同一异常期的提醒去重标记。 */
    public static void onMonitoringTick(Context ctx) {
        Context app = ctx.getApplicationContext();
        SharedPreferences p = RegionChecker.prefs(app);
        if (!p.getBoolean(RegionChecker.KEY_HAS_STATE, false)) return;
        RegionChecker.Result cached = new RegionChecker.Result();
        cached.state = p.getInt(RegionChecker.KEY_STATE,
                RegionChecker.STATE_YELLOW);
        cached.checkedAt = p.getLong(RegionChecker.KEY_LAST_CHECK, 0);
        onCheckResult(app, cached);
    }

    /**
     * 警告页弹窗去重:开关开且本轮异常尚未弹过时返回 true 并
     * 记标记(同一异常期只弹一次,转绿由 onCheckResult 重置)。
     */
    public static boolean shouldShowWarningDialog(Context ctx) {
        if (!enabled(ctx)) return false;
        if (NetAccess.monitorOnly(ctx)) return false; // v24 不提醒:不弹清缓存弹窗
        if (RegionChecker.prefs(ctx).getBoolean(
                RegionChecker.KEY_CACHE_GUIDE_DIALOG_DONE, false)) {
            return false;
        }
        RegionChecker.prefs(ctx).edit()
                .putBoolean(RegionChecker.KEY_CACHE_GUIDE_DIALOG_DONE,
                        true)
                .apply();
        return true;
    }
}
