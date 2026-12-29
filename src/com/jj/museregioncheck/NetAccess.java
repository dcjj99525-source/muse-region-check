package com.jj.museregioncheck;

import android.content.Context;

/**
 * v15 Muse 联网全关时仅监测不提醒(jj 要求)。
 *
 * 联网权限可读性调研(无 root,普通应用):
 * - NetworkPolicyManager.getUidPolicy(uid):隐藏 API,不在公开 SDK,
 *   且需签名/特权权限 MANAGE_NETWORK_POLICY,普通应用调不了。
 * - ConnectivityManager.getRestrictBackgroundStatus():公开 API,
 *   但只能查本应用自己的省流量状态,查不了 Muse。
 * - AppOpsManager:没有「移动数据/WiFi 分别开关」对应的公开 op;
 *   checkOpNoThrow 查其他应用的多数 op 也受限。
 * - 小米 HyperOS 的 per-app 联网控制(移动数据/WiFi 分别开关)
 *   由安全中心私有实现,无公开接口,状态不在公开 Settings 键里。
 * - NetworkStatsManager 查流量需「使用情况访问」特殊授权,且
 *   「最近没流量」推不出「权限已关」(应用没联网也一样),不可靠。
 * 结论:无法可靠自动读取 Muse 的联网开关状态。因此用
 * 「手动标记」:jj 在系统里关掉 Muse 全部联网后,在本应用点
 * 标记;重新打开任意一个联网权限后点回。界面/自检明确标注
 * 判定来源为手动标记,不假装自动检测。标记错了(实际还开着
 * 联网却标记全关)会漏提醒,风险在界面文案里明说。
 *
 * 行为:开关「联网全关时仅监测」开(默认)且手动标记全关 →
 * 仅监测模式:继续检测/记录历史/常驻通知显示结论,但不发异常
 * 高优先级通知、不弹警告页、不拦截打开、不强停(异常强停)、
 * 不提醒清缓存。息屏自动关闭是独立功能,不受此模式影响。
 * 任意联网开着(标记改回)或关掉本开关 → 恢复全部提醒;
 * 切回时若结论异常,立即实时复检并提醒一次。
 */
public final class NetAccess {

    private NetAccess() {}

    /** 开关「联网全关时仅监测」:默认开。 */
    public static boolean enabled(Context ctx) {
        return RegionChecker.prefs(ctx).getBoolean(
                RegionChecker.KEY_MONITOR_ONLY_WHEN_OFF, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        boolean was = monitorOnly(ctx);
        RegionChecker.prefs(ctx).edit().putBoolean(
                RegionChecker.KEY_MONITOR_ONLY_WHEN_OFF, on).apply();
        onModeMaybeChanged(ctx, was);
    }

    /** 手动标记:Muse 联网权限已全部关闭。默认否(有任意开启)。 */
    public static boolean manualAllOff(Context ctx) {
        return RegionChecker.prefs(ctx).getBoolean(
                RegionChecker.KEY_MUSE_NET_MANUAL_OFF, false);
    }

    public static void setManualAllOff(Context ctx, boolean off) {
        boolean was = monitorOnly(ctx);
        RegionChecker.prefs(ctx).edit().putBoolean(
                RegionChecker.KEY_MUSE_NET_MANUAL_OFF, off).apply();
        onModeMaybeChanged(ctx, was);
    }

    /** 当前是否仅监测模式(开关开且手动标记联网全关)。 */
    public static boolean monitorOnly(Context ctx) {
        return enabled(ctx) && manualAllOff(ctx);
    }

    /** 模式文案(主界面/常驻通知/自检共用)。 */
    public static String modeText(Context ctx) {
        if (monitorOnly(ctx)) {
            return "🔕 Muse 联网已关，仅监测不提醒"
                    + "(手动标记,非自动检测)";
        }
        if (!enabled(ctx)) {
            return "联网全关仅监测:关(联网全关也照常提醒拦截)";
        }
        return "Muse 联网:有任意开启(手动标记),"
                + "异常照常提醒拦截";
    }

    /**
     * 模式切换记日志;从仅监测切回提醒模式时立即实时复检,
     * 结论异常则提醒一次(强停/清缓存由检测落盘路径统一处理,
     * 仅监测期间未置已执行标记,切回后这轮会正常触发)。
     */
    private static void onModeMaybeChanged(Context ctx, boolean was) {
        boolean now = monitorOnly(ctx);
        if (was == now) return;
        final Context app = ctx.getApplicationContext();
        RegionChecker.addHistoryEvent(app, now
                ? "进入仅监测模式(Muse 联网全关,手动标记):"
                        + "只检测记录,不提醒/不拦截/不强停"
                : "退出仅监测模式,恢复提醒拦截");
        RegionCheckService.refreshResident(app);
        if (!now) {
            RegionChecker.asyncFreshCheck(app,
                    new RegionChecker.Callback() {
                        @Override
                        public void onResult(RegionChecker.Result r,
                                             int oldState) {
                            if (r.state
                                    != RegionChecker.STATE_GREEN
                                    && !monitorOnly(app)) {
                                Notifications.alert(app,
                                        "已恢复提醒:当前区域异常",
                                        r.stateText() + "。"
                                                + r.notesText()
                                                + "。Muse 联网已开,"
                                                + "变绿再登录。");
                            }
                        }
                    });
        }
    }
}
