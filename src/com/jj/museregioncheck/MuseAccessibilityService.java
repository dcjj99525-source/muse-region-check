package com.jj.museregioncheck;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

import java.util.Collection;
import java.util.Set;

/**
 * 无障碍拦截 v3:只看前台窗口包名(canRetrieveWindowContent=false,不读内容)。
 * - v12 实时反应:目标窗口出现的第一时间就处理,不等定时检测——
 *   当前结论非绿或已过期 → 立即阻止(回桌面+警告页+强停后台进程),
 *   并立即触发实时复检(全新检测),复检绿灯后用户再打开才放行;
 *   复检期间目标再出现仍先阻止。事件去抖:同一目标 5 秒内重复
 *   拦截只弹回+强停,不重复弹警告页/通知;目标内部页面切换
 *   (前台包名未变)不重复触发复检。
 * - 状态新鲜且绿 → 放行,进入前台加密监测(每 30 秒),并立即
 *   触发实时复检;复检变非绿且目标仍是最近一次窗口事件的前台
 *   包名(期间无其他应用窗口事件)→ 弹回桌面+强停。
 *   取舍:不读窗口内容,只能用事件流判断前台;若用户已切走,切走本身
 *   会产生其他包名的窗口事件,不会误弹。极端情况下事件丢失可能误弹一次,
 *   重新打开即可,优先避免在不支持区域停留登录。
 */
public class MuseAccessibilityService extends AccessibilityService {

    private long lastBlockMs = 0;
    private String lastBlockPkg = "";
    private volatile String lastForegroundPkg = "";
    private long lastEnsureMs = 0;
    private static MuseAccessibilityService instance;

    /**
     * v9:状态转异常时,若拦截目标正在前台,弹回桌面使其退后台,
     * 之后 TargetStopper 才能 killBackgroundProcesses 杀掉它
     * (前台进程杀不掉)。只看包名,不读窗口内容。
     * 返回是否执行了弹回。
     */
    public static boolean ejectForegroundTarget(
            android.content.Context ctx, Collection<String> pkgs) {
        // v24:标记联网全关也照常弹回拦截,只抑制警告页弹窗
        MuseAccessibilityService s = instance;
        if (s == null) return false;
        if (!pkgs.contains(s.lastForegroundPkg)) return false;
        s.performGlobalAction(GLOBAL_ACTION_HOME);
        if (NetAccess.monitorOnly(ctx)) return true; // 不弹警告页
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(MainActivity.EXTRA_WARNING, true);
        intent.putExtra(MainActivity.EXTRA_WARNING_TEXT,
                "状态异常，已停止目标应用");
        try { ctx.startActivity(intent); } catch (Exception ignored) {}
        return true;
    }

    /**
     * 保活锚点(借鉴样本「李跳跳」:无障碍服务由系统绑定、进程重要性高,
     * 划掉后台/重启后系统会自动重绑)。重绑时顺带恢复常驻前台服务;
     * 之后窗口事件里每 5 分钟至多检查一次常驻是否还活着,死了就拉起。
     * 只看包名,不读窗口内容,不改变拦截逻辑。
     */
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        lastEnsureMs = System.currentTimeMillis();
        KeepAlive.ensureRunning(this, "accessibility");
    }

    private void ensureResidentAlive() {
        long now = System.currentTimeMillis();
        if (now - lastEnsureMs < 5L * 60L * 1000L) return;
        lastEnsureMs = now;
        if (!RegionCheckService.isRunning()) {
            KeepAlive.ensureRunning(this, "accessibility");
        } else {
            KeepAlive.heartbeat(this, "accessibility");
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null
                || event.getEventType()
                        != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        // 输入法/系统界面是瞬态窗口,不代表目标离开前台:
        // 不更新前台记录,避免误退加密监测/误判弹回对象
        if (pkg.equals("com.android.systemui")
                || pkg.contains("inputmethod")) {
            return;
        }
        String prevPkg = lastForegroundPkg;
        lastForegroundPkg = pkg;
        ensureResidentAlive();
        Set<String> targets = RegionChecker.getTargets(this);
        if (!targets.contains(pkg)) {
            // 目标离开前台(含回到本应用警告页):退出加密监测
            RegionCheckService.setTargetForeground(false);
            return;
        }
        // 目标窗口出现:第一时间反应,不等定时检测。
        // newlyForeground=刚从别的应用切过来(内部页面切换不算)
        boolean newlyForeground = !pkg.equals(prevPkg);
        RegionCheckService.setTargetForeground(true);

        // v24:标记 Muse 联网全关也照常拦截/强停(fail-closed
        // 不放松),不提醒模式只在 block() 里抑制通知/警告页。

        boolean stale = RegionChecker.isStale(this);
        int state = RegionChecker.currentState(this);
        int effective = RegionChecker.effectiveState(this);

        if (effective == RegionChecker.STATE_GREEN) {
            // v8 软过期放行:过期超 30 分钟仍无新结果才走到这里,
            // 通知一次并立即重检,重检非绿仍弹回
            if (stale && RegionChecker.isSoftStaleRelease(this)) {
                long lastCheck = RegionChecker.prefs(this).getLong(
                        RegionChecker.KEY_LAST_CHECK, 0);
                long notified = RegionChecker.prefs(this).getLong(
                        RegionChecker.KEY_SOFT_RELEASE_NOTIFIED, 0);
                if (notified != lastCheck) {
                    RegionChecker.prefs(this).edit().putLong(
                            RegionChecker.KEY_SOFT_RELEASE_NOTIFIED,
                            lastCheck).apply();
                    if (!NetAccess.monitorOnly(this)) {
                        Notifications.info(this,
                                "状态过期超 30 分钟，软过期放行",
                                "重检一直无结果,按软过期设置先放行并继续"
                                        + "重检;结论变非绿将立即拦截。");
                    }
                }
            }
            if (!newlyForeground) return; // 内部切页,不重复复检
            // 放行 + 立即实时复检(全新检测);复检变非绿且目标
            // 仍在前台则立即弹回+强停(经 TargetStopper 统一路径)
            final String targetPkg = pkg;
            RegionChecker.asyncFreshCheck(this,
                    new RegionChecker.Callback() {
                        @Override
                        public void onResult(RegionChecker.Result r,
                                             int oldState) {
                            if (r.state != RegionChecker.STATE_GREEN
                                    && targetPkg.equals(lastForegroundPkg)) {
                                block("打开时实时复检变非绿:"
                                                + r.notesText(),
                                        targetPkg,
                                        "区域状态已变化，已阻止打开 Muse",
                                        "实时复检结论非绿("
                                                + r.notesText()
                                                + ")。换到合规网络后重新"
                                                + "检测，变绿再登录。");
                            }
                        }
                    });
            return;
        }

        // 非绿或过期:窗口出现即立即阻止,不等任何定时检测;
        // 同时立即触发实时复检,绿灯后用户再打开才放行
        if (stale && state == RegionChecker.STATE_GREEN) {
            block(RegionChecker.softStale(this)
                            ? "状态过期(软过期,30 分钟内拦截重检)"
                            : "状态过期(>10 分钟)",
                    pkg, "状态过期已拦截，正在实时复检",
                    "上次检测超过 10 分钟,先阻止打开 Muse,"
                            + "实时复检变绿后再打开登录。");
        } else if (state == RegionChecker.STATE_RED) {
            block("红灯:不支持区域/偏离锁定国家", pkg,
                    "当前在不支持区域，已阻止打开 Muse",
                    "已拦截目标应用的打开。换到合规网络后重新检测，变绿再登录。");
        } else {
            block("黄灯:无法确认区域安全", pkg,
                    "无法确认区域安全，已阻止打开 Muse",
                    "当前检测结论为黄色。换到合规网络后重新检测，变绿再登录。");
        }
        if (newlyForeground) {
            RegionChecker.asyncFreshCheck(this, null);
        }
    }

    private void block(String trigger, String pkg,
                       String title, String text) {
        long now = System.currentTimeMillis();
        // 去抖:同一目标 5 秒内重复出现只弹回+强停,
        // 不重复弹警告页/发通知/记日志,避免警告刷屏
        boolean repeat = pkg.equals(lastBlockPkg)
                && now - lastBlockMs < 5000;
        lastBlockMs = now;
        lastBlockPkg = pkg;
        performGlobalAction(GLOBAL_ACTION_HOME);
        // v9:弹回桌面后延时杀其后台进程,不让它留在后台保持会话
        TargetStopper.stopOneAfterBlock(this, pkg);
        if (repeat) return;
        RegionChecker.recordBlock(this, trigger, pkg);
        // v24 不提醒模式:拦截/强停已执行,只抑制通知与警告页
        if (NetAccess.monitorOnly(this)) return;
        Notifications.alert(this, title, text);
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(MainActivity.EXTRA_WARNING, true);
        intent.putExtra(MainActivity.EXTRA_WARNING_TEXT, title);
        startActivity(intent);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        RegionCheckService.setTargetForeground(false);
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }
}
