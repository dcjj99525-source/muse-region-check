package com.jj.museregioncheck;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.UserManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Muse 登录区域确认 v4:多信号 fail-closed 检测 + 常驻服务 + 多目标拦截。
 * 绿色(且状态新鲜)才可打开;红/黄/过期按钮禁用、目标应用被拦截。
 * 只做检测提醒,无代理/伪装/绕过功能。
 */
public class MainActivity extends Activity {

    public static final String EXTRA_WARNING = "warning";
    public static final String EXTRA_WARNING_TEXT = "warning_text";

    private TextView statusView;
    private TextView detailView;
    private TextView targetView;
    private TextView lockView;
    private TextView checklistView;
    private Button strictButton;
    private Button asnLockButton;
    private Button vpnButton; // 要求本检测应用走 VPN 开关
    private Button travelButton; // v8 差旅模式
    private Button softStaleButton; // v8 软过期
    private Button forceStopButton; // v9 状态异常强停目标
    private Button openRecheckButton; // v12 打开前实时复检
    private Button fastMonitorButton; // v12 前台加密监测
    private Button screenOffButton; // v13 息屏自动关闭 Muse
    private Button cacheGuideButton; // v14 异常时提醒清理缓存
    private Button monitorOnlyButton; // v15 联网全关时仅监测开关
    private Button museNetMarkButton; // v15 手动标记 Muse 联网全关
    private int openRecheckGen = 0; // v12 复检代次(超时后忽略旧回调启动)
    private RegionChecker.Result lastResult;
    private TextView historyView;
    // v16 界面:深色卡片化 + 分组收纳 + 日志折叠(纯界面,不改逻辑)
    private LinearLayout currentContainer;
    private TextView statusBadge;
    private TextView historySummary;
    private TextView metricCountry, metricIpType, metricChecked, metricMode;
    private TextView historyHeader;
    private LinearLayout historyBody;
    private boolean historyExpanded;
    private static final int C_BG = Color.rgb(11, 16, 32);
    private static final int C_CARD = Color.rgb(20, 27, 46);
    private static final int C_BORDER = Color.rgb(38, 48, 77);
    private static final int C_TEXT = Color.rgb(232, 236, 245);
    private static final int C_MUTED = Color.rgb(147, 160, 184);
    private static final int C_ACCENT = Color.rgb(45, 212, 191);
    private Button recheckButton;
    private Button openButton;
    private TextView openModeView; // v10 当前打开方式
    private Button openModeButton; // v10 切换优先方式
    private Button serviceButton;
    private Button batteryButton;
    private TextView keepAliveView;
    private volatile boolean checking = false;
    // v6 一键自检 / 一键恢复 / 设置备份
    private TextView selfCheckSummary;
    private LinearLayout selfCheckList;
    private boolean pendingSelfCheck = false;
    private boolean pendingRepairReport = false;
    private String lastSelfCheckText = "";
    private final List<String> repairDone = new ArrayList<String>();
    private final List<Integer> manualQueue = new ArrayList<Integer>();
    private boolean awaitingManualReturn = false;
    private boolean pendingSetup = false;
    private final List<String> setupDone = new ArrayList<String>();
    private static final String KEY_SNAPSHOTS = "settings_snapshots";
    private static final int REQ_EXPORT_DOC = 1001;
    private static final int REQ_IMPORT_DOC = 1002;
    // 自检项点击动作
    private static final int ACT_NONE = 0, ACT_LOCK = 1, ACT_REPAIR = 2,
            ACT_ACCESSIBILITY = 3, ACT_NOTIFICATION = 4, ACT_BATTERY = 5,
            ACT_AUTOSTART = 6, ACT_TARGETS = 7, ACT_POWER = 8,
            ACT_NOTIF_CHANNEL = 9, ACT_HYPEROS_LOCK = 10,
            ACT_HYPEROS_POPUP = 11, ACT_BROWSERS = 12;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        int pad = dp(16);
        root.setPadding(pad, dp(20), pad, dp(24));
        currentContainer = root;

        TextView title = new TextView(this);
        title.setText("Muse 登录区域确认");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(C_TEXT);
        root.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("绿灯才打开 · 异常自动拦截");
        subtitle.setTextSize(13);
        subtitle.setTextColor(C_MUTED);
        subtitle.setPadding(0, dp(4), 0, dp(4));
        root.addView(subtitle);

        // 首屏核心状态卡:大字状态 + 状态徽标 + 详情 + 主操作
        LinearLayout hero = card(root);
        currentContainer = hero;
        statusBadge = new TextView(this);
        statusBadge.setText("● 检测中");
        statusBadge.setTextSize(12);
        statusBadge.setTextColor(Color.rgb(230, 180, 60));
        statusBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusBadge.setBackground(pillBg(Color.rgb(46, 40, 18),
                Color.rgb(120, 95, 30)));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hero.addView(statusBadge, badgeLp);

        statusView = new TextView(this);
        statusView.setTextSize(28);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setTextColor(C_TEXT);
        statusView.setPadding(0, dp(12), 0, dp(10));
        hero.addView(statusView);

        detailView = new TextView(this);
        detailView.setTextSize(14);
        detailView.setTextColor(C_MUTED);
        detailView.setLineSpacing(0, 1.45f);

        // v16 顶部指标卡:大数值 + 小标签,两列横排,不堆信息墙
        LinearLayout metricRow1 = new LinearLayout(this);
        metricRow1.setOrientation(LinearLayout.HORIZONTAL);
        metricCountry = metricCell(metricRow1, "出口国家", "—");
        metricIpType = metricCell(metricRow1, "IP 类型", "—");
        hero.addView(metricRow1);
        LinearLayout metricRow2 = new LinearLayout(this);
        metricRow2.setOrientation(LinearLayout.HORIZONTAL);
        metricChecked = metricCell(metricRow2, "上次检测", "—");
        metricMode = metricCell(metricRow2, "监测模式", "正常监测");
        hero.addView(metricRow2);

        // 检测详情默认收起,点开看全量字段
        final TextView detailToggle = new TextView(this);
        detailToggle.setTextSize(13);
        detailToggle.setTextColor(C_ACCENT);
        detailToggle.setPadding(0, dp(12), 0, dp(2));
        hero.addView(detailToggle);
        final boolean[] detailExpanded = {getSharedPreferences("ui",
                MODE_PRIVATE).getBoolean("ui_detail_expanded", false)};
        Runnable applyDetail = new Runnable() {
            @Override public void run() {
                detailView.setVisibility(detailExpanded[0]
                        ? View.VISIBLE : View.GONE);
                detailToggle.setText(detailExpanded[0]
                        ? "检测详情  ▾" : "检测详情  ▸");
            }
        };
        hero.addView(detailView);
        applyDetail.run();
        detailToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                detailExpanded[0] = !detailExpanded[0];
                getSharedPreferences("ui", MODE_PRIVATE).edit()
                        .putBoolean("ui_detail_expanded", detailExpanded[0])
                        .apply();
                detailView.setVisibility(detailExpanded[0]
                        ? View.VISIBLE : View.GONE);
                detailToggle.setText(detailExpanded[0]
                        ? "检测详情  ▾" : "检测详情  ▸");
            }
        });

        recheckButton = addButton(root, "重新检测", dp(24),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { startCheck(); }
                });

        openButton = addButton(root, "打开 Muse", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        // v15 仅监测模式(Muse 联网全关,手动标记):
                        // Muse 无联网,打开不会异常登录,直接打开
                        if (NetAccess.monitorOnly(MainActivity.this)) {
                            Toast.makeText(MainActivity.this,
                                    "🔕 Muse 联网已关(手动标记),"
                                            + "仅监测不提醒,直接打开",
                                    Toast.LENGTH_LONG).show();
                            openMuse();
                            return;
                        }
                        // v12 打开前实时复检(默认开):先全新检测,
                        // 绿灯才启动,不用缓存结论
                        if (RegionChecker.openRecheck(MainActivity.this)) {
                            openWithRecheck();
                            return;
                        }
                        // 关闭复检时退回旧逻辑:点击时验新鲜度
                        if (RegionChecker.effectiveState(MainActivity.this)
                                != RegionChecker.STATE_GREEN) {
                            openButton.setEnabled(false);
                            Toast.makeText(MainActivity.this,
                                    "状态已过期或非绿,正在重检",
                                    Toast.LENGTH_SHORT).show();
                            startCheck();
                            return;
                        }
                        openMuse();
                    }
                });
        openButton.setEnabled(false);
        openButton.setTextSize(18);
        openButton.setTypeface(Typeface.DEFAULT_BOLD);
        openButton.setTextColor(Color.rgb(6, 32, 28));
        openButton.setMinHeight(dp(58));
        StateListDrawable openBg = new StateListDrawable();
        openBg.addState(new int[]{android.R.attr.state_enabled},
                pillBg(C_ACCENT, C_ACCENT));
        openBg.addState(new int[]{},
                pillBg(Color.rgb(40, 52, 74), C_BORDER));
        openButton.setBackground(openBg);
        openModeView = new TextView(this);
        openModeView.setTextSize(13);
        openModeView.setTextColor(C_MUTED);
        openModeView.setPadding(0, dp(10), 0, 0);
        hero.addView(openModeView);
        openModeButton = addButton(root, "", dp(8),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        boolean chrome = !RegionChecker
                                .openChromeFirst(MainActivity.this);
                        RegionChecker.setOpenChromeFirst(
                                MainActivity.this, chrome);
                        refreshOpenMode();
                        Toast.makeText(MainActivity.this,
                                chrome ? "已切换:Chrome 优先打开 muse.ai"
                                        : "已切换:Muse 应用优先",
                                Toast.LENGTH_SHORT).show();
                    }
                });

        addButton(root, "选择 Muse 应用（手动指定打开目标）", dp(8),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        pickMuseApp();
                    }
                });

        addButton(root, "🧹 清理 Muse 缓存（引导）", dp(8),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showCacheGuideDialog();
                    }
                });

        currentContainer = collapsible(root, "工具与自检",
                "一键自检 / 修复 / 设置 / 备份", "ui_tools_expanded", false);
        addButton(root, "🔍 一键自检（环境一致性清单）", dp(4),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { runSelfCheck(); }
                });
        addButton(root, "🛠 一键修复（自愈：重启常驻+兜底链）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { runRepair(); }
                });
        addButton(root, "🔧 一键设置（全部设到环境一致）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        runOneClickSetup();
                    }
                });
        addButton(root, "↩ 一键恢复（回到修改前设置）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        restoreLatestSnapshot();
                    }
                });
        addButton(root, "查看修改前备份（快照）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showSnapshots();
                    }
                });
        selfCheckSummary = new TextView(this);
        selfCheckSummary.setTextSize(14);
        selfCheckSummary.setTextColor(C_MUTED);
        selfCheckSummary.setPadding(0, dp(12), 0, dp(4));
        selfCheckSummary.setText("点「一键自检」逐项检查环境一致性与保活状态,"
                + "每项可点跳转修复。");
        currentContainer.addView(selfCheckSummary);
        selfCheckList = new LinearLayout(this);
        selfCheckList.setOrientation(LinearLayout.VERTICAL);
        currentContainer.addView(selfCheckList);
        addButton(root, "复制自检结果（脱敏，可发给排查）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        copySelfCheck();
                    }
                });
        addButton(root, "导出设置备份（JSON）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        exportSettings();
                    }
                });
        addButton(root, "导入设置恢复（JSON）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        importSettings();
                    }
                });


        currentContainer = collapsible(root, "拦截与开关设置",
                "国家锁定 / 严格模式 / 强停 / 监测开关", "ui_settings_expanded",
                false);
        targetView = new TextView(this);
        targetView.setTextSize(14);
        targetView.setTextColor(C_TEXT);
        targetView.setPadding(0, dp(4), 0, 0);
        currentContainer.addView(targetView);

        lockView = new TextView(this);
        lockView.setTextSize(14);
        lockView.setTextColor(C_TEXT);
        lockView.setPadding(0, dp(12), 0, 0);
        currentContainer.addView(lockView);

        addButton(root, "锁定当前出口国家", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        lockCurrentCountry();
                    }
                });
        addButton(root, "选择锁定国家", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        pickLockCountry();
                    }
                });
        addButton(root, "解锁锁定国家", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        confirmUnlock();
                    }
                });
        asnLockButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleAsnLock();
                    }
                });
        strictButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        boolean on = !RegionChecker
                                .strictMode(MainActivity.this);
                        RegionChecker.setStrictMode(MainActivity.this, on);
                        refreshStrictButton(); refreshAsnLockButton();
        refreshVpnButton();
                        Toast.makeText(MainActivity.this,
                                on ? "严格模式已开:数据中心IP/时区/SIM"
                                        + "不一致也拦截"
                                        : "严格模式已关:环境警告只提示",
                                Toast.LENGTH_LONG).show();
                        startCheck();
                    }
                });

        vpnButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        boolean on = !RegionChecker
                                .requireVpn(MainActivity.this);
                        RegionChecker.setRequireVpn(
                                MainActivity.this, on);
                        refreshVpnButton();
                        Toast.makeText(MainActivity.this,
                                on ? "已开启「要求本检测应用走 VPN」:本应用未走"
                                        + "VPN 时将拦截打开 Muse"
                                        : "已关闭「要求本检测应用走 VPN」:"
                                        + "本应用未走隧道只提示不拦截"
                                        + "(路由器侧代理选这个)",
                                Toast.LENGTH_LONG).show();
                        startCheck();
                    }
                });

        travelButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleTravelMode();
                    }
                });
        softStaleButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleSoftStale();
                    }
                });
        forceStopButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleForceStop();
                    }
                });
        openRecheckButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleOpenRecheck();
                    }
                });
        fastMonitorButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleFastMonitor();
                    }
                });
        screenOffButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleScreenOffStop();
                    }
                });
        cacheGuideButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleCacheGuide();
                    }
                });
        monitorOnlyButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleMonitorOnly();
                    }
                });
        museNetMarkButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toggleMuseNetMark();
                    }
                });
        addButton(root, "拦截记录（原因 / 标记误报）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showBlockLog();
                    }
                });

        currentContainer = collapsible(root, "环境与保活",
                "一致性清单 / 拦截目标 / 常驻与权限", "ui_env_expanded", false);
        TextView checklistTitle = new TextView(this);
        checklistTitle.setText("环境一致性自检");
        checklistTitle.setTextSize(15);
        checklistTitle.setTypeface(Typeface.DEFAULT_BOLD);
        checklistTitle.setTextColor(C_TEXT);
        checklistTitle.setPadding(0, dp(4), 0, dp(8));
        currentContainer.addView(checklistTitle);
        checklistView = new TextView(this);
        checklistView.setTextSize(14);
        checklistView.setTextColor(C_MUTED);
        checklistView.setLineSpacing(0, 1.45f);
        checklistView.setText("检测后显示");
        currentContainer.addView(checklistView);

        addButton(root, "选择拦截目标应用（可多选）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { pickTargetApps(); }
                });

        serviceButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { toggleService(); }
                });

        addButton(root, "跳转无障碍设置（开启拦截）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showAccessibilityGuide();
                    }
                });

        addButton(root, "申请通知权限", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        requestNotificationPermission();
                    }
                });

        batteryButton = addButton(root, "", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        requestBatteryWhitelist();
                    }
                });

        TextView keepAliveTitle = new TextView(this);
        keepAliveTitle.setText("保活清单（小米）");
        keepAliveTitle.setTextSize(15);
        keepAliveTitle.setTypeface(Typeface.DEFAULT_BOLD);
        keepAliveTitle.setTextColor(C_TEXT);
        keepAliveTitle.setPadding(0, dp(18), 0, dp(8));
        currentContainer.addView(keepAliveTitle);
        keepAliveView = new TextView(this);
        keepAliveView.setTextSize(14);
        keepAliveView.setTextColor(C_MUTED);
        keepAliveView.setLineSpacing(0, 1.45f);
        currentContainer.addView(keepAliveView);

        addButton(root, "开启自启动（小米自启动管理）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openMiuiAutostart();
                    }
                });
        addButton(root, "省电策略设为无限制（小米）", dp(12),
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openMiuiPowerSave();
                    }
                });

        TextView note = new TextView(this);
        note.setText("红色/黄色/状态过期(>10 分钟)时按钮禁用、目标应用会被拦截,"
                + "无法打开 Muse;换到合规网络后重新检测,变绿再登录。\n"
                + "常驻需手动开启:通知权限、无障碍服务(设置里找「Muse 区域拦截」)。\n"
                + "小米保活三件套:①自启动开(上方按钮)②省电策略无限制"
                + "(上方按钮)③最近任务里长按本应用卡片→锁定后台任务。\n"
                + "划掉后台后靠无障碍锚点+周期任务+闹钟兜底恢复;"
                + "但「强行停止」后任何应用都无法自启,必须手动打开一次。\n"
                + "打开前实时复检:点「打开 Muse」先全新检测几秒,绿灯才启动;"
                + "前台加密监测:Muse 在前台时每 30 秒轻量探测(Cloudflare+"
                + "muse.ai,异常立即全量复检;全量三源每 5 分钟或 IP/网络变化时,"
                + "出错立即关闭 Muse,离开前台恢复 5 分钟一次——加密只在用 "
                + "Muse 期间,耗电/流量略增。\n"
                + "HyperOS 补充:关闭「锁屏后清理内存」、允许「后台弹出界面」;"
                + "JobScheduler 可能延迟或失效、锁屏久了唤醒延迟,"
                + "常驻前台服务才是保活主力。\n"
                + "清理 Muse 缓存:本应用无 root,无法自动清除其他应用"
                + "的缓存/数据,只能引导你去 Muse 应用信息页手动点"
                + "「存储和缓存 → 清除缓存」;清缓存通常保留登录,"
                + "「清除存储空间/清除数据」会掉登录,不要点。\n"
                + "联网全关仅监测:系统不开放读取其他应用联网开关的"
                + "接口,本应用无法自动知道 Muse 的移动数据/WiFi "
                + "是否已关,只能靠你手动标记。在系统里关掉 Muse "
                + "全部联网后点「标记 Muse 联网已全部关闭」,进入"
                + "仅监测(只检测记录,不提醒/不拦截/不强停);重新"
                + "打开任意一个联网权限后务必点回「有任意开启」,"
                + "否则会漏提醒。息屏自动关闭不受此模式影响。");
        note.setTextSize(13);
        note.setTextColor(C_MUTED);
        note.setLineSpacing(0, 1.45f);
        note.setPadding(0, dp(4), 0, 0);
        collapsible(root, "使用说明", "拦截规则 / 保活 / 缓存 / 仅监测",
                "ui_note_expanded", false).addView(note);

        // v16 日志收纳:默认收起,只露标题+条数+最新一条,展开限高滚动
        LinearLayout historyCard = card(root);
        historyHeader = new TextView(this);
        historyHeader.setTextSize(16);
        historyHeader.setTypeface(Typeface.DEFAULT_BOLD);
        historyHeader.setTextColor(C_TEXT);
        historyCard.addView(historyHeader);
        historySummary = new TextView(this);
        historySummary.setTextSize(13);
        historySummary.setTextColor(C_MUTED);
        historySummary.setPadding(0, dp(6), 0, 0);
        historySummary.setMaxLines(2);
        historyCard.addView(historySummary);
        historyBody = new LinearLayout(this);
        historyBody.setOrientation(LinearLayout.VERTICAL);
        ScrollView historyScroll = new ScrollView(this);
        historyView = new TextView(this);
        historyView.setTextSize(13);
        historyView.setTextColor(C_MUTED);
        historyView.setLineSpacing(0, 1.4f);
        historyView.setPadding(0, dp(10), 0, 0);
        historyScroll.addView(historyView);
        historyBody.addView(historyScroll,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(280)));
        historyCard.addView(historyBody);
        historyExpanded = getSharedPreferences("ui", MODE_PRIVATE)
                .getBoolean("ui_history_expanded", false);
        applyHistoryExpanded();
        View.OnClickListener historyToggle = new View.OnClickListener() {
            @Override public void onClick(View v) {
                historyExpanded = !historyExpanded;
                getSharedPreferences("ui", MODE_PRIVATE).edit()
                        .putBoolean("ui_history_expanded", historyExpanded)
                        .apply();
                applyHistoryExpanded();
            }
        };
        historyHeader.setOnClickListener(historyToggle);
        historySummary.setOnClickListener(historyToggle);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
        scroll.addView(root);
        setContentView(scroll);

        // v5 升级迁移:常驻已开的用户自动补排 job/闹钟兜底链
        if (KeepAlive.serviceEnabled(this)) {
            KeepAlive.setServiceEnabled(this, true);
        }
        refreshTargetText();
        refreshLockText();
        refreshStrictButton(); refreshAsnLockButton();
        refreshVpnButton();
        refreshTravelButton();
        refreshSoftStaleButton();
        refreshForceStopButton();
        refreshOpenRecheckButton();
        refreshFastMonitorButton();
        refreshScreenOffButton();
        refreshCacheGuideButton();
        refreshMonitorOnlyButtons();
        refreshOpenMode();
        refreshServiceButton();
        refreshBatteryButton();
        refreshKeepAlive();
        refreshHistory();
        handleWarningIntent(getIntent());
        startCheck();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWarningIntent(intent);
        refreshHistory();
        startCheck();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTargetText();
        refreshLockText();
        refreshStrictButton(); refreshAsnLockButton();
        refreshVpnButton();
        refreshTravelButton();
        refreshSoftStaleButton();
        refreshForceStopButton();
        refreshOpenRecheckButton();
        refreshFastMonitorButton();
        refreshScreenOffButton();
        refreshCacheGuideButton();
        refreshMonitorOnlyButtons();
        refreshOpenMode();
        refreshServiceButton();
        refreshBatteryButton();
        refreshKeepAlive();
        refreshHistory();
        if (awaitingManualReturn) {
            awaitingManualReturn = false;
            continueManualGuide();
        } else if (RegionChecker.isStale(this)) {
            startCheck();
        }
    }

    private void handleWarningIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_WARNING, false)) {
            String text = intent.getStringExtra(EXTRA_WARNING_TEXT);
            statusView.setTextColor(Color.rgb(198, 40, 40));
            statusView.setText("🔴 " + (text != null && text.length() > 0
                    ? text : "当前在不支持区域，已阻止打开 Muse"));
            openButton.setEnabled(false);
            // v14 警告页增加「去清理缓存」入口:同一异常期只弹一次
            if (CacheGuide.shouldShowWarningDialog(this)) {
                showCacheGuideDialog();
            }
        }
    }

    // ---------- v14 引导清理 Muse 缓存(无 root 只引导) ----------
    /** 弹窗给出清理步骤,点「去清理缓存」跳 Muse 应用信息页;
     *  无目标应用时提示先手动选择。 */
    private void showCacheGuideDialog() {
        final String pkg = findMuseAppPkg();
        if (pkg == null) {
            new AlertDialog.Builder(this)
                    .setTitle("🧹 清理 Muse 缓存（引导）")
                    .setMessage("未找到 Muse 应用(手动指定/自动识别"
                            + "均无),无法打开它的应用信息页。\n"
                            + "请先点「选择 Muse 应用」手动指定,"
                            + "再来清理缓存。\n"
                            + "本应用无 root,无法自动清除其他应用的"
                            + "缓存/数据,只能引导手动清理;"
                            + "清缓存通常保留登录,清数据会掉登录慎点。")
                    .setPositiveButton("去选择 Muse 应用",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d,
                                                    int w) {
                                    pickMuseApp();
                                }
                            })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("🧹 清理 Muse 缓存（引导）")
                .setMessage("目标应用:" + labelForPkg(pkg)
                        + " (" + pkg + ")\n"
                        + CacheGuide.stepsText(this, pkg))
                .setPositiveButton("去清理缓存",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int w) {
                                if (!CacheGuide.openAppDetails(
                                        MainActivity.this, pkg)) {
                                    Toast.makeText(MainActivity.this,
                                            "打不开应用信息页,请在系统"
                                                    + "设置→应用里手动找 "
                                                    + labelForPkg(pkg),
                                            Toast.LENGTH_LONG).show();
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshCacheGuideButton() {
        if (cacheGuideButton == null) return;
        cacheGuideButton.setText(CacheGuide.enabled(this)
                ? "异常时提醒清理缓存:开（默认,红/黄提醒一次）"
                : "异常时提醒清理缓存:关（异常时不提醒清缓存）");
    }

    private void toggleCacheGuide() {
        if (!CacheGuide.enabled(this)) {
            CacheGuide.setEnabled(this, true);
            refreshCacheGuideButton();
            Toast.makeText(this,
                    "已开启:区域红/黄时提醒一次引导清理 Muse 缓存",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭异常时提醒清理缓存?")
                .setMessage("关闭后区域异常时不再提醒清理 Muse 缓存"
                        + "(主界面「🧹 清理 Muse 缓存」按钮仍可"
                        + "手动用)。确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int w) {
                                CacheGuide.setEnabled(
                                        MainActivity.this, false);
                                refreshCacheGuideButton();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private Button addButton(LinearLayout root, String text, int topMargin,
                             View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(C_TEXT);
        b.setMinHeight(dp(50));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setBackground(pillBg(Color.rgb(27, 36, 58), C_BORDER));
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        (currentContainer != null ? currentContainer : root).addView(b, lp);
        return b;
    }

    // ---------- v16 界面组件(深色卡片/胶囊/折叠分组) ----------
    /** 指标格:小灰标签在上、大数值在下,细描边小卡。 */
    private TextView metricCell(LinearLayout row, String label, String value) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(14));
        g.setColor(Color.rgb(16, 22, 38));
        g.setStroke(dp(1), C_BORDER);
        cell.setBackground(g);
        cell.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextSize(11);
        lab.setTextColor(C_MUTED);
        cell.addView(lab);
        TextView val = new TextView(this);
        val.setText(value);
        val.setTextSize(19);
        val.setTypeface(Typeface.DEFAULT_BOLD);
        val.setTextColor(C_TEXT);
        val.setPadding(0, dp(3), 0, 0);
        val.setMaxLines(1);
        cell.addView(val);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.topMargin = dp(10);
        lp.rightMargin = dp(8);
        row.addView(cell, lp);
        return val;
    }

    private GradientDrawable pillBg(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(999));
        g.setColor(fill);
        g.setStroke(dp(1), stroke);
        return g;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(20));
        g.setColor(C_CARD);
        g.setStroke(dp(1), C_BORDER);
        c.setBackground(g);
        c.setElevation(dp(2));
        int p = dp(16);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        parent.addView(c, lp);
        return c;
    }

    /** 可折叠分组卡:标题+摘要+箭头,展开状态存 SharedPreferences。 */
    private LinearLayout collapsible(LinearLayout parent, final String title,
                                     String summary, final String prefKey,
                                     boolean defaultExpanded) {
        LinearLayout c = card(parent);
        final TextView header = new TextView(this);
        header.setTextSize(16);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setTextColor(C_TEXT);
        c.addView(header);
        TextView sub = new TextView(this);
        sub.setText(summary);
        sub.setTextSize(13);
        sub.setTextColor(C_MUTED);
        sub.setPadding(0, dp(4), 0, 0);
        c.addView(sub);
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(10), 0, 0);
        c.addView(body);
        final boolean[] expanded = {getSharedPreferences("ui", MODE_PRIVATE)
                .getBoolean(prefKey, defaultExpanded)};
        Runnable apply = new Runnable() {
            @Override public void run() {
                body.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
                header.setText(title + (expanded[0] ? "  ▾" : "  ▸"));
            }
        };
        apply.run();
        View.OnClickListener toggle = new View.OnClickListener() {
            @Override public void onClick(View v) {
                expanded[0] = !expanded[0];
                getSharedPreferences("ui", MODE_PRIVATE).edit()
                        .putBoolean(prefKey, expanded[0]).apply();
                body.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
                header.setText(title + (expanded[0] ? "  ▾" : "  ▸"));
            }
        };
        header.setOnClickListener(toggle);
        sub.setOnClickListener(toggle);
        return body;
    }

    private void applyHistoryExpanded() {
        if (historyBody == null) return;
        historyBody.setVisibility(historyExpanded
                ? View.VISIBLE : View.GONE);
        if (historyHeader != null) {
            String t = historyHeader.getText().toString()
                    .replace("  ▾", "").replace("  ▸", "");
            if (t.length() == 0) t = "最近检测记录";
            historyHeader.setText(t + (historyExpanded ? "  ▾" : "  ▸"));
        }
    }

    private void setStatusBadge(String text, int fg, int bg, int stroke) {
        if (statusBadge == null) return;
        statusBadge.setText(text);
        statusBadge.setTextColor(fg);
        statusBadge.setBackground(pillBg(bg, stroke));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private String labelForPkg(String pkg) {
        try {
            ApplicationInfo ai = getPackageManager()
                    .getApplicationInfo(pkg, 0);
            return String.valueOf(getPackageManager()
                    .getApplicationLabel(ai));
        } catch (Exception e) {
            return pkg;
        }
    }


    // ---------- v10/v11 打开 Muse:手动指定 > 自动识别 > Chrome > 默认浏览器 ----------
    /** Chrome 各版本包名(正式/Beta/Dev/Canary)。 */
    private static final String[] CHROME_PKGS = {
            "com.android.chrome", "com.chrome.beta",
            "com.chrome.dev", "com.chrome.canary"};

    private boolean isChromePkg(String pkg) {
        for (String c : CHROME_PKGS) if (c.equals(pkg)) return true;
        return false;
    }

    /** 识别 Muse 应用包名:手动指定优先,其次已选拦截目标中名称含
     *  Muse 的,再已装可启动应用中名称含 Muse 的(排除本应用与浏览器)。 */
    private String findMuseAppPkg() {
        String manual = RegionChecker.manualMusePkg(this);
        if (manual.length() > 0 && !manual.equals(getPackageName())
                && getPackageManager()
                        .getLaunchIntentForPackage(manual) != null) {
            return manual;
        }
        PackageManager pm = getPackageManager();
        for (String pkg : RegionChecker.getTargets(this)) {
            if (isMuseApp(pkg)) return pkg;
        }
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo info : pm.queryIntentActivities(query, 0)) {
            String pkg = info.activityInfo.packageName;
            if (isMuseApp(pkg)) return pkg;
        }
        return null;
    }

    private boolean isMuseApp(String pkg) {
        if (pkg == null || pkg.equals(getPackageName())) return false;
        if (isChromePkg(pkg)) return false;
        String label = labelForPkg(pkg);
        if (label.toLowerCase(Locale.US).contains("muse")) {
            return getPackageManager().getLaunchIntentForPackage(pkg)
                    != null;
        }
        return false;
    }

    /** 找到的 Chrome 包名(任一版本),没有返回 null。 */
    private String findChromePkg() {
        for (String pkg : CHROME_PKGS) {
            try {
                getPackageManager().getPackageInfo(pkg, 0);
                return pkg;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 手动指定 Muse 应用:列全部可启动应用(名称+包名)单选。 */
    private void pickMuseApp() {
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = getPackageManager()
                .queryIntentActivities(query, 0);
        final List<String> labels = new ArrayList<String>();
        final List<String> pkgs = new ArrayList<String>();
        List<ResolveInfo> sorted = new ArrayList<ResolveInfo>(infos);
        Collections.sort(sorted, new Comparator<ResolveInfo>() {
            @Override public int compare(ResolveInfo a, ResolveInfo b) {
                return String.valueOf(a.loadLabel(getPackageManager()))
                        .compareTo(String.valueOf(
                                b.loadLabel(getPackageManager())));
            }
        });
        String manual = RegionChecker.manualMusePkg(this);
        // 第一项:清除手动指定,恢复自动识别
        pkgs.add("");
        labels.add("（自动识别,不手动指定）");
        for (ResolveInfo info : sorted) {
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || pkgs.contains(pkg)) continue;
            pkgs.add(pkg);
            labels.add(info.loadLabel(getPackageManager()) + "\n" + pkg
                    + (pkg.equals(manual) ? "  ← 当前指定" : ""));
        }
        if (pkgs.size() <= 1) {
            Toast.makeText(this, "没找到可启动的应用",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        int checked = Math.max(0, pkgs.indexOf(manual));
        new AlertDialog.Builder(this)
                .setTitle("选择 Muse 应用（打开按钮将启动它）")
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]),
                        checked,
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                String pkg = pkgs.get(which);
                                RegionChecker.setManualMusePkg(
                                        MainActivity.this, pkg);
                                refreshOpenMode();
                                Toast.makeText(MainActivity.this,
                                        pkg.length() == 0
                                                ? "已恢复自动识别"
                                                : "已指定:"
                                                        + labelForPkg(pkg)
                                                        + " (" + pkg + ")",
                                        Toast.LENGTH_LONG).show();
                                d.dismiss();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * v12 打开前实时复检:强制全新检测(不搭旧检测的车),
     * 绿灯才启动 Muse/Chrome;红/黄不启动并显示原因;
     * 超时(底层 deadline+2 秒)无结果按黄灯处理不启动(迟到结论只更新界面)。
     */
    private void openWithRecheck() {
        if (checking) {
            Toast.makeText(this, "正在实时检查,请稍候",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        checking = true;
        final int gen = ++openRecheckGen;
        openButton.setEnabled(false);
        recheckButton.setEnabled(false);
        statusView.setTextColor(Color.rgb(230, 150, 0));
        statusView.setText("🟡 正在实时检查…绿灯才打开 Muse");
        final android.os.Handler handler =
                new android.os.Handler(getMainLooper());
        final Runnable timeout = new Runnable() {
            @Override public void run() {
                if (gen != openRecheckGen || !checking) return;
                openRecheckGen++; // 迟到回调不再启动
                checking = false;
                recheckButton.setEnabled(true);
                openButton.setEnabled(false);
                statusView.setTextColor(Color.rgb(230, 150, 0));
                statusView.setText("🟡 实时检查超时(18 秒),"
                        + "按黄灯处理,未打开 Muse");
                Toast.makeText(MainActivity.this,
                        "实时检查超时,未打开 Muse;网络恢复后重试",
                        Toast.LENGTH_LONG).show();
            }
        };
        handler.postDelayed(timeout,
                RegionChecker.OPEN_RECHECK_TIMEOUT_MS);
        RegionChecker.asyncFreshCheck(this,
                new RegionChecker.Callback() {
                    @Override
                    public void onResult(RegionChecker.Result r,
                                         int oldState) {
                        handler.removeCallbacks(timeout);
                        boolean launch = gen == openRecheckGen;
                        showResult(r);
                        if (!launch) return; // 已超时,只更新界面
                        if (r.state == RegionChecker.STATE_GREEN) {
                            openMuse();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "实时检查非绿,未打开 Muse:"
                                            + r.stateText()
                                            + (r.notesText().length() > 0
                                                    ? "(" + r.notesText()
                                                            + ")" : ""),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
    }

    // ---------- v12 打开前实时复检 / 前台加密监测开关(默认开) ----------
    private void refreshOpenRecheckButton() {
        if (openRecheckButton == null) return;
        openRecheckButton.setText(RegionChecker.openRecheck(this)
                ? "打开前实时检查:开（默认,绿灯才打开）"
                : "打开前实时检查:关（按缓存结论打开）");
    }

    private void toggleOpenRecheck() {
        if (!RegionChecker.openRecheck(this)) {
            RegionChecker.setOpenRecheck(this, true);
            refreshOpenRecheckButton();
            Toast.makeText(this,
                    "已开启:点「打开 Muse」先实时检测,绿灯才启动",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭打开前实时检查?")
                .setMessage("关闭后点「打开 Muse」将按最近一次缓存结论"
                        + "直接打开,不再当场复检。出口刚变化时可能"
                        + "在错误区域打开。确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setOpenRecheck(
                                        MainActivity.this, false);
                                refreshOpenRecheckButton();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshFastMonitorButton() {
        if (fastMonitorButton == null) return;
        fastMonitorButton.setText(RegionChecker.fastMonitor(this)
                ? "前台加密监测:开（默认,Muse 前台时每30秒检测）"
                : "前台加密监测:关（始终每5分钟检测）");
    }

    private void toggleFastMonitor() {
        if (!RegionChecker.fastMonitor(this)) {
            RegionChecker.setFastMonitor(this, true);
            refreshFastMonitorButton();
            RegionCheckService.refreshFastMode();
            Toast.makeText(this,
                    "已开启:Muse 在前台时每 30 秒检测,出错立即关闭",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭前台加密监测?")
                .setMessage("关闭后 Muse 在前台时也只每 5 分钟检测一次,"
                        + "区域出错最迟 5 分钟才关闭 Muse。"
                        + "确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setFastMonitor(
                                        MainActivity.this, false);
                                refreshFastMonitorButton();
                                RegionCheckService.refreshFastMode();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- v13 息屏自动关闭 Muse 开关(默认开) ----------
    private void refreshScreenOffButton() {
        if (screenOffButton == null) return;
        screenOffButton.setText(RegionChecker.screenOffStop(this)
                ? "息屏自动关闭 Muse:开（默认,息屏即强停）"
                : "息屏自动关闭 Muse:关（息屏后 Muse 留在后台）");
    }

    private void toggleScreenOffStop() {
        if (!RegionChecker.screenOffStop(this)) {
            RegionChecker.setScreenOffStop(this, true);
            refreshScreenOffButton();
            Toast.makeText(this,
                    "已开启:息屏即自动关闭 Muse(需常驻服务运行,"
                            + "服务被杀时靠兜底链补查)",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭息屏自动关闭 Muse?")
                .setMessage("关闭后息屏时 Muse 将留在后台保持会话,"
                        + "区域变化只能靠定时检测发现。确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setScreenOffStop(
                                        MainActivity.this, false);
                                refreshScreenOffButton();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- v15 联网全关仅监测 + 手动标记(无 API 可自动读) ----------
    private void refreshMonitorOnlyButtons() {
        if (monitorOnlyButton != null) {
            monitorOnlyButton.setText(NetAccess.enabled(this)
                    ? "联网全关时仅监测:开（默认,全关只记录不提醒）"
                    : "联网全关时仅监测:关（全关也照常提醒拦截）");
        }
        if (museNetMarkButton != null) {
            museNetMarkButton.setText(NetAccess.manualAllOff(this)
                    ? "🔕 已标记:Muse 联网全部关闭（点改回有任意开启）"
                    : "标记 Muse 联网已全部关闭（当前:有任意开启）");
        }
    }

    private void toggleMonitorOnly() {
        if (!NetAccess.enabled(this)) {
            NetAccess.setEnabled(this, true);
            refreshMonitorOnlyButtons();
            refreshOpenMode();
            Toast.makeText(this,
                    "已开启:标记 Muse 联网全关后仅监测不提醒",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭「联网全关时仅监测」?")
                .setMessage("关闭后即使 Muse 联网全关,区域异常也"
                        + "照常通知/拦截/强停。确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int w) {
                                NetAccess.setEnabled(
                                        MainActivity.this, false);
                                refreshMonitorOnlyButtons();
                                refreshOpenMode();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleMuseNetMark() {
        if (NetAccess.manualAllOff(this)) {
            NetAccess.setManualAllOff(this, false);
            refreshMonitorOnlyButtons();
            refreshOpenMode();
            Toast.makeText(this,
                    "已标记:Muse 联网有任意开启,恢复提醒拦截,"
                            + "正在实时复检",
                    Toast.LENGTH_LONG).show();
            startCheck();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("标记 Muse 联网已全部关闭?")
                .setMessage("请先确认已在系统设置里关掉 Muse 的"
                        + "移动数据和 WiFi 联网(两个都关)。\n"
                        + "本应用无接口自动读取该状态,这是手动标记:"
                        + "标记后进入仅监测,只检测记录,不提醒/"
                        + "不拦截/不强停。\n"
                        + "之后只要重新打开任意一个联网权限,务必"
                        + "回来点回「有任意开启」,否则区域异常会"
                        + "漏提醒。")
                .setPositiveButton("已全部关闭,标记",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int w) {
                                NetAccess.setManualAllOff(
                                        MainActivity.this, true);
                                refreshMonitorOnlyButtons();
                                refreshOpenMode();
                                Toast.makeText(MainActivity.this,
                                        NetAccess.enabled(
                                                MainActivity.this)
                                                ? "🔕 已进入仅监测:"
                                                        + "只记录不提醒"
                                                : "已标记全关,但"
                                                        + "「仅监测」开关"
                                                        + "是关的,仍会提醒",
                                        Toast.LENGTH_LONG).show();
                            }
                        })
                .setNeutralButton("去 Muse 应用信息页",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int w) {
                                String pkg = findMuseAppPkg();
                                if (pkg == null
                                        || !CacheGuide
                                                .openAppDetails(
                                                        MainActivity
                                                                .this,
                                                        pkg)) {
                                    Toast.makeText(
                                            MainActivity.this,
                                            "未找到 Muse 应用,请先"
                                                    + "手动指定",
                                            Toast.LENGTH_LONG)
                                            .show();
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshOpenMode() {
        if (openModeView == null) return;
        boolean chromeFirst = RegionChecker.openChromeFirst(this);
        String musePkg = findMuseAppPkg();
        String chromePkg = findChromePkg();
        boolean manual = RegionChecker.manualMusePkg(this).length() > 0
                && RegionChecker.manualMusePkg(this).equals(musePkg);
        String how;
        if (!chromeFirst && musePkg != null) {
            how = "打开方式:Muse 应用「" + labelForPkg(musePkg)
                    + "」(" + musePkg + ")"
                    + (manual ? "[手动指定]" : "[自动识别]");
        } else if (chromePkg != null) {
            how = "打开方式:Chrome「" + labelForPkg(chromePkg) + "」("
                    + chromePkg + ")打开 muse.ai"
                    + (!chromeFirst ? "(未找到 Muse 应用)" : "");
        } else {
            how = "打开方式:未找到 Muse 应用与 Chrome,"
                    + "将用默认浏览器打开 muse.ai;"
                    + "请点「选择 Muse 应用」手动指定";
        }
        how += "\n监测模式:" + (RegionCheckService.isFastMode()
                ? "⚡ 前台加密监测中(每 30 秒轻量探测,5 分钟全量)"
                : RegionChecker.fastMonitor(this)
                        ? "常规(每 5 分钟全量;Muse 前台时 30 秒轻量探测)"
                        : "常规(每 5 分钟,加密监测已关)")
                + (RegionChecker.openRecheck(this)
                        ? ";打开前实时检查:开"
                        : ";打开前实时检查:关")
                + (RegionChecker.screenOffStop(this)
                        ? ";息屏自动关闭:开"
                        : ";息屏自动关闭:关")
                + (CacheGuide.enabled(this)
                        ? ";异常提醒清缓存:开"
                        : ";异常提醒清缓存:关")
                + "\n" + NetAccess.modeText(this);
        openModeView.setText(how);
        if (openModeButton != null) {
            openModeButton.setText(chromeFirst
                    ? "打开优先方式:Chrome 优先(点切换为应用优先)"
                    : "打开优先方式:Muse 应用优先(点切换为 Chrome 优先)");
        }
    }

    private void openMuse() {
        boolean chromeFirst = RegionChecker.openChromeFirst(this);
        if (!chromeFirst) {
            String pkg = findMuseAppPkg();
            if (pkg != null) {
                Intent i = getPackageManager()
                        .getLaunchIntentForPackage(pkg);
                if (i != null) {
                    try {
                        startActivity(i);
                        return;
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        // Chrome(任一版本)打开 muse.ai;无 Chrome 退默认浏览器并提示
        Intent web = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://muse.ai/"));
        String chromePkg = findChromePkg();
        if (chromePkg != null) {
            web.setPackage(chromePkg);
            try {
                startActivity(web);
                return;
            } catch (Exception ignored) {
                web.setPackage(null);
            }
        } else {
            Toast.makeText(this, "未找到 Muse 应用与 Chrome,"
                    + "用默认浏览器打开 muse.ai;"
                    + "可在主界面「选择 Muse 应用」手动指定",
                    Toast.LENGTH_LONG).show();
        }
        try {
            startActivity(web);
        } catch (Exception e) {
            Toast.makeText(this, "打不开 muse.ai:" + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void refreshTargetText() {
        Set<String> targets = RegionChecker.getTargets(this);
        if (targets.isEmpty()) {
            targetView.setText("拦截目标应用:未选择");
            return;
        }
        List<String> names = new ArrayList<String>();
        for (String pkg : targets) names.add(labelForPkg(pkg));
        Collections.sort(names);
        StringBuilder sb = new StringBuilder();
        sb.append("拦截目标应用:").append(targets.size()).append(" 个\n");
        for (String n : names) sb.append("· ").append(n).append("\n");
        targetView.setText(sb.toString().trim());
    }

    private void pickTargetApps() {
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = getPackageManager()
                .queryIntentActivities(query, 0);
        final List<String> labels = new ArrayList<String>();
        final List<String> pkgs = new ArrayList<String>();
        List<ResolveInfo> sorted = new ArrayList<ResolveInfo>(infos);
        Collections.sort(sorted, new Comparator<ResolveInfo>() {
            @Override public int compare(ResolveInfo a, ResolveInfo b) {
                return String.valueOf(a.loadLabel(getPackageManager()))
                        .compareTo(String.valueOf(
                                b.loadLabel(getPackageManager())));
            }
        });
        for (ResolveInfo info : sorted) {
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || pkgs.contains(pkg)) continue;
            pkgs.add(pkg);
            labels.add(info.loadLabel(getPackageManager()) + "\n" + pkg);
        }
        if (pkgs.isEmpty()) {
            Toast.makeText(this, "没找到可启动的应用", Toast.LENGTH_SHORT).show();
            return;
        }
        final Set<String> selected = RegionChecker.getTargets(this);
        final boolean[] checked = new boolean[pkgs.size()];
        for (int i = 0; i < pkgs.size(); i++) {
            checked[i] = selected.contains(pkgs.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("选择拦截目标应用（可多选）")
                .setMultiChoiceItems(labels.toArray(new CharSequence[0]),
                        checked,
                        new DialogInterface.OnMultiChoiceClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which,
                                                boolean isChecked) {
                                if (isChecked) selected.add(pkgs.get(which));
                                else selected.remove(pkgs.get(which));
                            }
                        })
                .setPositiveButton("保存",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                RegionChecker.setTargets(MainActivity.this,
                                        new HashSet<String>(selected));
                                refreshTargetText();
                                Toast.makeText(MainActivity.this,
                                        "已选 " + selected.size()
                                                + " 个拦截目标",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshLockText() {
        String code = RegionChecker.lockCode(this);
        String name = RegionChecker.lockName(this);
        lockView.setText(code.length() == 0
                ? "锁定国家:未锁定(建议锁定常用出口国家,防跳变)"
                : "锁定国家:" + name + " (" + code
                        + "),偏离即红灯拦截");
    }

    private void refreshVpnButton() {
        if (vpnButton == null) return;
        vpnButton.setText(RegionChecker.requireVpn(this)
                ? "要求本检测应用走 VPN:开（未走隧道拦截）"
                : "要求本检测应用走 VPN:关（未走隧道只提示）");
    }

    private void refreshAsnLockButton() {
        if (asnLockButton == null) return;
        String locked = RegionChecker.lockAsns(this);
        asnLockButton.setText(locked.length() > 0
                ? "常用 ASN 锁定:" + locked + "（偏离拦截，点此管理）"
                : "常用 ASN 锁定:未锁定（点此锁定当前出口 ASN）");
    }

    private void toggleAsnLock() {
        final String locked = RegionChecker.lockAsns(this);
        final String current = lastResult != null
                ? RegionChecker.normalizeAsn(lastResult.asn) : "";
        if (locked.length() == 0) {
            if (current.length() == 0) {
                Toast.makeText(this, "先检测出口，拿到 ASN 后再锁定",
                        Toast.LENGTH_LONG).show();
                startCheck();
                return;
            }
            RegionChecker.setLockAsns(this, current);
            refreshAsnLockButton();
            Toast.makeText(this, "已锁定常用 ASN:" + current
                    + "，偏离将拦截", Toast.LENGTH_LONG).show();
            startCheck();
            return;
        }
        CharSequence[] items = current.length() > 0
                && !("," + locked + ",").contains("," + current + ",")
                ? new CharSequence[]{"把当前 ASN " + current + " 加入锁定",
                        "解除 ASN 锁定"}
                : new CharSequence[]{"解除 ASN 锁定"};
        new AlertDialog.Builder(this)
                .setTitle("常用 ASN 锁定:" + locked)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d,
                                                  int which) {
                        if (which == 0 && current.length() > 0
                                && !("," + locked + ",")
                                        .contains("," + current + ",")) {
                            RegionChecker.setLockAsns(MainActivity.this,
                                    locked + "," + current);
                            Toast.makeText(MainActivity.this,
                                    "已加入常用 ASN:" + current,
                                    Toast.LENGTH_LONG).show();
                        } else {
                            RegionChecker.setLockAsns(MainActivity.this,
                                    "");
                            Toast.makeText(MainActivity.this,
                                    "已解除 ASN 锁定",
                                    Toast.LENGTH_LONG).show();
                        }
                        refreshAsnLockButton();
                        startCheck();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshStrictButton() {
        strictButton.setText(RegionChecker.strictMode(this)
                ? "严格模式:开（环境警告也拦截）"
                : "严格模式:关（环境警告只提示）");
    }

    private void lockCurrentCountry() {
        if (lastResult == null || lastResult.countryCode.length() == 0) {
            Toast.makeText(this, "先等检测出出口国家", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        final String code = lastResult.countryCode
                .toUpperCase(Locale.US);
        final String name = lastResult.country;
        new AlertDialog.Builder(this)
                .setTitle("锁定国家")
                .setMessage("锁定为 " + name + " (" + code + ")?\n"
                        + "之后出口偏离该国将红灯拦截,哪怕该国本身支持。"
                        + "建议同时把代理固定为该国节点、关闭自动测速切换。")
                .setPositiveButton("锁定",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setLock(MainActivity.this,
                                        code, name);
                                refreshLockText();
                                startCheck();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickLockCountry() {
        final String[][] countries = {
                {"US", "美国"}, {"JP", "日本"}, {"TW", "中国台湾"},
                {"HK", "中国香港"}, {"SG", "新加坡"}, {"KR", "韩国"},
                {"GB", "英国"}, {"DE", "德国"}, {"FR", "法国"},
                {"CA", "加拿大"}, {"AU", "澳大利亚"}, {"NL", "荷兰"},
                {"CH", "瑞士"}, {"SE", "瑞典"}, {"NZ", "新西兰"},
                {"IN", "印度"}, {"BR", "巴西"}, {"MX", "墨西哥"},
                {"ES", "西班牙"}, {"IT", "意大利"}};
        CharSequence[] labels = new CharSequence[countries.length];
        for (int i = 0; i < countries.length; i++) {
            labels[i] = countries[i][1] + " (" + countries[i][0] + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择锁定国家")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        final String code = countries[which][0];
                        final String name = countries[which][1];
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("确认改锁定")
                                .setMessage("锁定为 " + name + " (" + code
                                        + ")?改锁定本身也是一次国家"
                                        + "跳变,确认出口已切到该国再改。")
                                .setPositiveButton("锁定",
                                        new DialogInterface
                                                .OnClickListener() {
                                            @Override
                                            public void onClick(
                                                    DialogInterface dd,
                                                    int w) {
                                                RegionChecker.setLock(
                                                        MainActivity.this,
                                                        code, name);
                                                refreshLockText();
                                                startCheck();
                                            }
                                        })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmUnlock() {
        if (RegionChecker.lockCode(this).length() == 0) {
            Toast.makeText(this, "当前未锁定", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("解锁锁定国家")
                .setMessage("解锁后出口跳到其他国家将不再红灯拦截。"
                        + "国家频繁跳变是登录异常常见触发,确定解锁?")
                .setPositiveButton("解锁",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setLock(MainActivity.this,
                                        "", "");
                                refreshLockText();
                                startCheck();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshServiceButton() {
        boolean enabled = RegionChecker.prefs(this)
                .getBoolean(RegionChecker.KEY_SERVICE_ENABLED, false);
        serviceButton.setText(enabled ? "关闭常驻服务" : "开启常驻服务");
    }

    private void toggleService() {
        boolean enabled = RegionChecker.prefs(this)
                .getBoolean(RegionChecker.KEY_SERVICE_ENABLED, false);
        Intent service = new Intent(this, RegionCheckService.class);
        if (enabled) {
            stopService(service);
            KeepAlive.setServiceEnabled(this, false);
            Toast.makeText(this, "常驻服务已关闭", Toast.LENGTH_SHORT).show();
        } else {
            requestNotificationPermission();
            startForegroundService(service);
            KeepAlive.setServiceEnabled(this, true);
            KeepAlive.heartbeat(this, "ui");
            Toast.makeText(this, "常驻服务已开启", Toast.LENGTH_SHORT).show();
        }
        refreshServiceButton();
        refreshKeepAlive();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            Toast.makeText(this, "通知权限已开启", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshBatteryButton() {
        PowerManager pm = (PowerManager)
                getSystemService(Context.POWER_SERVICE);
        boolean whitelisted = pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryButton.setText(whitelisted
                ? "电池优化白名单:已加入"
                : "加入电池优化白名单（保活）");
        batteryButton.setEnabled(!whitelisted);
    }

    private void requestBatteryWhitelist() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, "请在系统设置里手动关闭本应用电池优化",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 保活清单:心跳新鲜度 + 各项开关状态(自启动/省电/锁任务无法编程读取,如实标注手动确认)。 */
    private void refreshKeepAlive() {
        if (keepAliveView == null) return;
        boolean enabled = KeepAlive.serviceEnabled(this);
        long hb = KeepAlive.lastHeartbeatMs(this);
        String hbText;
        if (hb <= 0) {
            hbText = "🟡 上次心跳:无记录";
        } else {
            long mins = (System.currentTimeMillis() - hb) / 60000L;
            String when = new SimpleDateFormat("MM-dd HH:mm:ss",
                    Locale.CHINA).format(new Date(hb));
            String src = KeepAlive.lastHeartbeatSource(this);
            hbText = (mins <= 10 ? "🟢" : "🔴") + " 上次心跳:" + when
                    + "(" + mins + " 分钟前"
                    + (src.length() > 0 ? "," + src : "") + ")"
                    + (mins > 10 && enabled
                            ? "——常驻可能已被杀,检查下方三件套" : "");
        }
        PowerManager pm = (PowerManager)
                getSystemService(Context.POWER_SERVICE);
        boolean whitelisted = pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        keepAliveView.setText(
                (enabled ? "🟢" : "🟡") + " 常驻服务:"
                        + (enabled ? "开" : "关") + "\n"
                + hbText + "\n"
                + (whitelisted ? "🟢" : "🟡") + " 电池优化白名单:"
                        + (whitelisted ? "已加入" : "未加入") + "\n"
                + "⬜ 自启动:开(手动确认,点下方按钮)\n"
                + "⬜ 省电策略:无限制(手动确认,点下方按钮)\n"
                + "⬜ 锁定后台任务:最近任务长按卡片→锁定(手动确认)\n"
                + "⬜ 关闭锁屏后清理内存(HyperOS,手动确认)\n"
                + "⬜ 允许后台弹出界面(HyperOS,手动确认)\n"
                + (accessibilityEnabled() ? "🟢" : "🔴")
                + " 无障碍「Muse 区域拦截」:"
                + (accessibilityEnabled()
                        ? "已开启(保活锚点+拦截)"
                        : "未开启!拦截失效,点上方按钮按引导开启")
                + "\n"
                + (RegionCheckService.isRunning()
                        ? "🟢 " + KeepAlive.fgsUptimeText(this) + "\n"
                        : "")
                + (KeepAlive.standbyLevel(this) == 0 ? "🟢"
                        : KeepAlive.standbyLevel(this) == 2 ? "🔴" : "🟡")
                + " " + KeepAlive.standbyText(this) + "\n"
                + (KeepAlive.lastExitLevel(this) == 0 ? "🟢"
                        : KeepAlive.lastExitLevel(this) == 2 ? "🔴" : "🟡")
                + " " + KeepAlive.lastExitText(this) + "\n"
                + "注:JobScheduler 可能延迟或失效,"
                + "锁屏久了唤醒延迟,常驻前台服务是主力");
    }

    /**
     * v22 无障碍开启/恢复引导:侧载应用在 Android 13+ 开关可能
     * 灰色(受限制的设置),先去应用信息允许,再去无障碍开启。
     */
    private void showAccessibilityGuide() {
        awaitingManualReturn = true;
        new AlertDialog.Builder(this)
                .setTitle("开启无障碍「Muse 区域拦截」")
                .setMessage("1. 点「去无障碍设置」,找到「Muse 区域拦截」"
                        + "并开启(只看前台包名,不读屏幕内容)。\n"
                        + "2. 开关是灰色点不了:先点「去应用信息」,在"
                        + "右上角 ⋮ 里选「允许受限制的设置」(Android "
                        + "13+ 侧载应用限制),再回无障碍设置开启。\n"
                        + "3. HyperOS 若提示风险,确认是本应用后继续;"
                        + "开启后回来会自动复检。")
                .setPositiveButton("去无障碍设置",
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface d, int w) {
                                try {
                                    startActivity(new Intent(Settings
                                            .ACTION_ACCESSIBILITY_SETTINGS));
                                } catch (Exception e) {
                                    openAppDetails(
                                            "在设置里找无障碍→已安装的应用");
                                }
                            }
                        })
                .setNeutralButton("去应用信息",
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface d, int w) {
                                openAppDetails("右上角 ⋮ → "
                                        + "允许受限制的设置");
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 小米自启动管理页;打不开则退到应用详情页。 */
    private void openMiuiAutostart() {
        try {
            Intent intent = new Intent();
            intent.setClassName("com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity");
            startActivity(intent);
            Toast.makeText(this, "找到「Muse 登录区域确认」打开自启动",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            openAppDetails("请在应用详情里打开「自启动」");
        }
    }

    /** 小米省电策略页(HiddenAppsConfigActivity);打不开退到电池优化设置。 */
    private void openMiuiPowerSave() {
        try {
            Intent intent = new Intent();
            intent.setClassName("com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity");
            intent.putExtra("package_name", getPackageName());
            intent.putExtra("package_label", "Muse 登录区域确认");
            startActivity(intent);
            Toast.makeText(this, "省电策略选「无限制」", Toast.LENGTH_LONG)
                    .show();
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                openAppDetails("请在应用详情→省电策略里设为无限制");
            }
        }
    }

    private void openAppDetails(String hint) {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show();
        }
    }

    private void refreshHistory() {
        String text = RegionChecker.historyText(this);
        historyView.setText(text);
        // v16 收起摘要:条数徽标 + 最新一条;新日志不自动展开
        int count = 0;
        String latest = "";
        if (text.length() > 0 && !"暂无检测记录".equals(text)) {
            String[] lines = text.split("\n");
            count = lines.length;
            latest = lines[0];
        }
        if (historyHeader != null) {
            historyHeader.setText("最近检测记录"
                    + (count > 0 ? "  ·  " + count + " 条" : ""));
        }
        if (historySummary != null) {
            historySummary.setText(count > 0
                    ? "最新:" + latest : "暂无检测记录");
        }
        applyHistoryExpanded();
    }

    private String checklistText(RegionChecker.Result r) {
        StringBuilder sb = new StringBuilder();
        // 出口 vs 锁定
        if (r.lockCode.length() == 0) {
            sb.append("🟡 锁定国家:未锁定\n");
        } else if (r.lockDeviation) {
            sb.append("🔴 出口 vs 锁定:").append(r.countryCode)
                    .append(" ≠ ").append(r.lockCode).append("\n");
        } else {
            sb.append("🟢 出口 vs 锁定:一致(").append(r.lockCode)
                    .append(")\n");
        }
        // v4/v6
        if (r.ipv6.length() == 0) {
            sb.append("🟢 IPv4/IPv6:无 IPv6 出口\n");
        } else if (r.ipv6Country.length() > 0
                && r.country.length() > 0
                && !r.ipv6Country.equals(r.country)) {
            sb.append("🟡 IPv4/IPv6 国家不一致(").append(r.country)
                    .append(" / ").append(r.ipv6Country).append(")\n");
        } else {
            sb.append("🟢 IPv4/IPv6 国家一致\n");
        }
        // IP 类型
        sb.append(r.hostingSuspect
                ? "🟡 IP 类型:疑似数据中心/代理("
                        + (r.connType.length() > 0 ? r.connType : "proxy")
                        + ")\n"
                : "🟢 IP 类型:" + (r.connType.length() > 0
                        ? r.connType : "未知,未见托管标记") + "\n");
        sb.append(r.sourceCount >= 2 && !r.sourcesDisagree
                ? "🟢 三源国家:" + r.sourceCount + "/3 一致\n"
                : "🟡 三源国家:" + r.sourceCount
                        + "/3 成功" + (r.sourcesDisagree
                                ? ",存在冲突" : ",不足两源") + "\n");
        sb.append(r.asnMismatch
                ? "🟡 ASN 核验:不一致/未知(拦截)\n"
                : "🟢 ASN 核验:一致(" + r.asn + ")\n");
        if (r.lockAsns.length() > 0) {
            sb.append(r.asnLockDeviation
                    ? "🟡 ASN 锁定:已偏离 " + r.lockAsns + "→" + r.asn + "\n"
                    : "🟢 ASN 锁定:一致(" + r.lockAsns + ")\n");
        }
        // v19 离线情报
        sb.append(r.torListHit
                ? "🟡 Tor 名单:出口命中官方出口名单(拦截)\n"
                : "🟢 Tor 名单:未命中\n");
        sb.append(r.riskBlock
                ? "🟡 离线分类:" + r.offlineCategory
                        + "且未锁定 ASN(拦截)\n"
                : r.offlineCategory.length() > 0
                        ? "🟢 离线分类:" + r.offlineCategory + "\n"
                        : "🟡 离线分类:无数据\n");
        sb.append("离线情报:").append(OfflineIntel.statusText(this))
                .append("\n");
        // 时区
        sb.append(r.tzMismatch ? "🟡 时区:设备 " : "🟢 时区:设备 ")
                .append(r.deviceTimezone)
                .append(" / 出口 ")
                .append(r.ipTimezone.length() > 0 ? r.ipTimezone : "未知")
                .append(r.tzMismatch ? "(偏移差>1小时)" : "")
                .append("\n");
        // SIM
        if (r.simCountry.length() == 0) {
            sb.append("🟡 SIM 国家:未知(无 SIM 或读不到)\n");
        } else {
            sb.append(r.simMismatch ? "🟡 SIM 国家:" : "🟢 SIM 国家:")
                    .append(r.simCountry)
                    .append(" / 出口 ")
                    .append(r.countryCode.length() > 0
                            ? r.countryCode : "未知")
                    .append("\n");
        }
        // 只描述本检测应用默认网络,不推断 Muse 的实际路由。
        if (r.vpnTransport) {
            sb.append("🟢 本检测应用 VPN:在线\n");
        } else if (r.vpnDown) {
            sb.append("🔴 本检测应用 VPN:未走(已要求,已拦截)\n");
        } else if (r.vpnBaselineSeen) {
            sb.append("🟡 本检测应用 VPN:未走(平时走 VPN,只提示)\n");
        } else {
            sb.append("🟢 本检测应用 VPN:未检测到(未要求,路由器代理可忽略)\n");
        }
        sb.append("🟡 Muse 应用路由:无法由本检测单独证明\n");
        // v7 多域名核对
        if (r.domainBlock) {
            sb.append("🔴 muse.ai 落点:与出口不一致(疑似分流)\n");
        } else if (r.museColo.length() > 0) {
            sb.append("🟢 muse.ai 机房:").append(r.museColo)
                    .append(r.museColoCountry.length() > 0
                            ? "(" + r.museColoCountry + ")" : "")
                    .append("\n");
        } else {
            sb.append("🟡 muse.ai 机房:未取到 cf-ray(仅提示)\n");
        }
        // v7 语言 / 系统代理 / ASN 突变
        sb.append(r.localeMismatch ? "🟡 系统语言:" : "🟢 系统语言:")
                .append(r.localeTag)
                .append(r.localeMismatch ? "(与出口国家常用语言不符,只提示)" : "")
                .append("\n");
        sb.append(r.systemProxy.length() > 0
                ? "🟡 系统代理:" + r.systemProxy + "(确认与预期一致)\n"
                : "🟢 系统代理:无\n");
        if (r.asnTypeMutation) {
            sb.append("🟡 IP 类型突变:").append(r.prevConnType)
                    .append("→").append(r.connType).append("\n");
        }
        // v23 出口一致性
        sb.append(r.dnsBlock ? "🟡 DNS 解析器:位于不支持地区(拦截)\n"
                : r.dnsMismatch ? "🟡 DNS 解析器:与出口不同国(仅提示)\n"
                : "🟢 DNS 解析器:" + (r.dnsServers.length() > 0
                        ? r.dnsServers : "未知") + "\n");
        sb.append(r.udpMismatch ? "🟡 UDP 出口:与 TCP 不同国(拦截)\n"
                : r.udpOk ? "🟢 UDP 出口:" + r.udpIp + "\n"
                : "🟡 UDP 出口:未取到(STUN 超时,仅提示)\n");
        if (r.cgnatLocal) sb.append("🟡 本地网络:CGNAT(运营商级 NAT)\n");
        if (r.homeRouting) sb.append("🟡 漫游路由:疑似 Home Routing 回母国\n");
        if (r.ipv6Prefix.length() > 0) {
            sb.append("IPv6 /64 前缀:").append(r.ipv6Prefix)
                    .append("::*\n");
        }
        sb.append(r.roaming == 1 ? "🟡 移动网络:漫游中(跳变放宽)\n"
                : r.roaming == 0 ? "🟢 移动网络:未漫游\n"
                : "🟡 移动网络:漫游状态未知\n");
        if (r.travelMode) {
            sb.append("🟡 差旅模式:开(锁定只通知,红灯仍拦截)\n");
        }
        // DNS
        sb.append(!r.dnsChecked ? "🟡 DNS:未检测"
                : r.dnsOk ? "🟢 DNS 解析 muse.ai:成功"
                : "🔴 DNS 解析 muse.ai:失败");
        if (!r.strictMode && (r.hostingSuspect || r.tzMismatch
                || r.simMismatch)) {
            sb.append("\n(黄项默认只警告;开严格模式才拦截)");
        }
        return sb.toString();
    }

    private void startCheck() {
        if (checking) return;
        checking = true;
        openButton.setEnabled(false);
        recheckButton.setEnabled(false);
        if (statusView.getText().length() == 0) {
            statusView.setTextColor(Color.DKGRAY);
            statusView.setText("正在检测当前出口…");
        }
        RegionChecker.asyncCheck(this, true, new RegionChecker.Callback() {
            @Override
            public void onResult(RegionChecker.Result r, int oldState) {
                showResult(r);
            }
        });
    }

    private void showResult(RegionChecker.Result r) {
        lastResult = r;
        checking = false;
        recheckButton.setEnabled(true);

        if (r.state == RegionChecker.STATE_RED) {
            statusView.setTextColor(Color.rgb(248, 113, 113));
            setStatusBadge("● 红灯 · 已拦截", Color.rgb(248, 113, 113),
                    Color.rgb(48, 22, 26), Color.rgb(140, 50, 55));
            openButton.setEnabled(false);
        } else if (r.state == RegionChecker.STATE_GREEN) {
            statusView.setTextColor(Color.rgb(74, 222, 128));
            setStatusBadge("● 绿灯 · 可打开", Color.rgb(74, 222, 128),
                    Color.rgb(16, 42, 30), Color.rgb(34, 110, 70));
            openButton.setEnabled(true);
        } else {
            statusView.setTextColor(Color.rgb(251, 191, 36));
            setStatusBadge("● 黄灯 · 已拦截", Color.rgb(251, 191, 36),
                    Color.rgb(46, 40, 18), Color.rgb(120, 95, 30));
            openButton.setEnabled(false);
        }
        if (NetAccess.monitorOnly(this)) {
            // v15 仅监测:显示模式,打开按钮可用(Muse 无联网)
            statusView.setText("🔕 Muse 联网已关，仅监测不提醒\n"
                    + r.stateText());
            openButton.setEnabled(true);
        } else {
            statusView.setText(r.stateText());
        }
        refreshOpenMode();

        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                Locale.CHINA).format(new Date(r.checkedAt));
        StringBuilder sb = new StringBuilder();
        sb.append("出口 IP:").append(r.ip.length() > 0 ? r.ip : "未知")
                .append("\n");
        sb.append("国家/地区:")
                .append(r.country.length() > 0 ? r.country : "未知");
        sb.append("(三源 ").append(r.sourceCount).append("/3:ipapi ");
        sb.append(r.countryCodeA.length() > 0 ? r.countryCodeA : "失败");
        sb.append(" / ipwho ");
        sb.append(r.countryCodeB.length() > 0 ? r.countryCodeB : "失败");
        sb.append(" / Cloudflare ");
        sb.append(r.countryCodeC.length() > 0 ? r.countryCodeC : "失败");
        sb.append(")");
        sb.append("\n");
        sb.append("城市:").append(r.city.length() > 0 ? r.city : "未知")
                .append("\n");
        sb.append("运营商:").append(r.org.length() > 0 ? r.org : "未知")
                .append("\n");
        sb.append("ASN:").append(r.asn.length() > 0 ? r.asn : "未知");
        if (r.connType.length() > 0) {
            sb.append(" · IP 类型:").append(r.connType);
            if (r.hostingSuspect) sb.append("(疑似数据中心/代理)");
        }
        sb.append("\n");
        if (r.ripeAsns.length() > 0) {
            sb.append("RIPE BGP ASN:").append(r.ripeAsns);
            if (r.ripePrefix.length() > 0)
                sb.append(" · 前缀 ").append(r.ripePrefix);
            sb.append("\n");
        }
        if (r.lockAsns.length() > 0) {
            sb.append("锁定 ASN:").append(r.lockAsns)
                    .append(r.asnLockDeviation ? "(已偏离,拦截)" : "(一致)")
                    .append("\n");
        }
        sb.append("移动网络:").append(r.roaming == 1 ? "漫游中"
                : r.roaming == 0 ? "未漫游" : "未知");
        if (r.simMcc.length() > 0 || r.networkMcc.length() > 0) {
            sb.append("(SIM MCC ").append(r.simMcc.length() > 0
                    ? r.simMcc : "未知").append(" / 网络 MCC ")
                    .append(r.networkMcc.length() > 0
                            ? r.networkMcc : "未知").append(")");
        }
        sb.append("\n");
        if (r.travelMode) sb.append("差旅模式:开(24 小时内)\n");
        sb.append("24 小时出口国家跳变:").append(r.jumps24h)
                .append(" 次\n");
        sb.append("IPv4 出口:")
                .append(r.ipv4.length() > 0 ? r.ipv4 : "未查到").append("\n");
        sb.append("IPv6 出口:");
        if (r.ipv6.length() > 0) {
            sb.append(r.ipv6);
            if (r.ipv6Country.length() > 0) {
                sb.append("(").append(r.ipv6Country).append(")");
            }
        } else {
            sb.append("无");
        }
        sb.append("\n");
        sb.append("网络验证:").append(!r.hasNetwork ? "无网络"
                : r.networkValidated ? "已验证" : "未验证(可能需登录门户)")
                .append("\n");
        sb.append("本检测应用 VPN:").append(r.vpnTransport ? "在线"
                : r.requireVpn ? "未走(已要求)" : "未走隧道")
                .append("\n");
        sb.append("Muse 应用路由:无法由本检测单独证明\n");
        if (r.museColo.length() > 0) {
            sb.append("muse.ai 机房:").append(r.museColo)
                    .append(r.museColoCountry.length() > 0
                            ? "(" + r.museColoCountry + ")" : "")
                    .append("\n");
        }
        if (r.museResolvedIp.length() > 0) {
            sb.append("muse.ai 解析 IP:")
                    .append(RegionChecker.maskIp(r.museResolvedIp))
                    .append(r.museResolvedCountry.length() > 0
                            ? "(" + r.museResolvedCountry
                                    + ",CDN 地址仅供参考)" : "")
                    .append("\n");
        }
        sb.append("系统语言:").append(r.localeTag)
                .append(r.localeMismatch ? "(与出口常用语言不符)" : "")
                .append("\n");
        if (r.systemProxy.length() > 0) {
            sb.append("系统代理:").append(r.systemProxy).append("\n");
        }
        sb.append("Muse 页面状态:")
                .append(r.museStatus > 0 ? String.valueOf(r.museStatus)
                        : "请求失败")
                .append("\n");
        if (r.museFinalUrl.length() > 0
                && !r.museFinalUrl.equals("https://muse.ai/")) {
            sb.append("Muse 最终地址:").append(r.museFinalUrl).append("\n");
        }
        sb.append("区域拦截字样:").append(r.blocked ? "有" : "无")
                .append("\n");
        sb.append("检测时间:").append(time);
        if (r.notesText().length() > 0) {
            sb.append("\n提示:").append(r.notesText());
        }
        detailView.setText(sb.toString());
        if (metricCountry != null) {
            metricCountry.setText(r.countryCode.length() > 0
                    ? r.countryCode
                    : (r.country.length() > 0 ? r.country : "未知"));
            metricIpType.setText(r.hostingSuspect ? "数据中心"
                    : (r.connType.length() > 0 ? r.connType : "未知"));
            metricChecked.setText(new SimpleDateFormat("HH:mm:ss",
                    Locale.CHINA).format(new Date(r.checkedAt)));
            metricMode.setText(NetAccess.monitorOnly(this) ? "仅监测"
                    : r.travelMode ? "差旅模式" : "正常监测");
        }
        checklistView.setText(checklistText(r));
        refreshLockText();
        refreshHistory();
        if (pendingSetup) {
            pendingSetup = false;
            applyOneClickSetup(r);
        }
        if (pendingSelfCheck) {
            pendingSelfCheck = false;
            buildSelfCheck(r);
        }
        if (pendingRepairReport) {
            pendingRepairReport = false;
            showRepairReport(r);
        }
    }

    // ---------- v6 一键自检 ----------
    private void runSelfCheck() {
        pendingSelfCheck = true;
        selfCheckSummary.setText("正在逐项自检…");
        if (checking) {
            Toast.makeText(this, "检测进行中,完成后自动出清单",
                    Toast.LENGTH_SHORT).show();
        } else {
            startCheck();
        }
    }

    private boolean accessibilityEnabled() {
        try {
            String enabled = Settings.Secure.getString(
                    getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            ComponentName mine = new ComponentName(this,
                    MuseAccessibilityService.class);
            for (String part : enabled.split(":")) {
                ComponentName cn = ComponentName.unflattenFromString(part);
                if (mine.equals(cn)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean notificationsEnabled() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private boolean batteryWhitelisted() {
        PowerManager pm = (PowerManager)
                getSystemService(Context.POWER_SERVICE);
        return pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    /** level: 0 绿 1 黄 2 红 3 手动确认 */
    private static class CheckItem {
        final int level; final String text; final int action;
        CheckItem(int level, String text, int action) {
            this.level = level; this.text = text; this.action = action;
        }
        String dot() {
            return level == 0 ? "🟢" : level == 2 ? "🔴"
                    : level == 3 ? "⬜" : "🟡";
        }
    }

    private List<CheckItem> collectItems(RegionChecker.Result r) {
        List<CheckItem> items = new ArrayList<CheckItem>();
        // 1 出口/锁定
        if (r.countryCode.length() == 0) {
            items.add(new CheckItem(2, "出口国家:未检测到", ACT_REPAIR));
        } else if (r.lockCode.length() == 0) {
            items.add(new CheckItem(1, "出口国家:" + r.country + "("
                    + r.countryCode + "),未锁定(点此锁定)", ACT_LOCK));
        } else if (r.lockDeviation) {
            items.add(new CheckItem(2, "出口偏离锁定:" + r.lockCode
                    + "→" + r.countryCode, ACT_NONE));
        } else {
            items.add(new CheckItem(0, "出口与锁定一致:" + r.country
                    + "(" + r.countryCode + ")", ACT_NONE));
        }
        // 2 v4/v6
        if (r.ipv6.length() == 0) {
            items.add(new CheckItem(0, "IPv4/IPv6:无 IPv6 出口", ACT_NONE));
        } else if (r.ipv6Country.length() > 0 && r.country.length() > 0
                && !r.ipv6Country.equals(r.country)) {
            items.add(new CheckItem(1, "IPv6 国家与主出口不一致("
                    + r.ipv6Country + " / " + r.country + ")", ACT_NONE));
        } else {
            items.add(new CheckItem(0, "IPv4/IPv6 国家一致", ACT_NONE));
        }
        // 3 IP 类型
        items.add(r.hostingSuspect
                ? new CheckItem(1, "IP 类型:疑似数据中心/代理("
                        + r.connType + "," + r.asn + ")", ACT_NONE)
                : new CheckItem(0, "IP 类型:"
                        + (r.connType.length() > 0 ? r.connType : "未知")
                        + "(" + r.asn + ")", ACT_NONE));
        // 4 时区(差旅模式不警告)
        items.add(new CheckItem(r.tzMismatch && !r.travelMode ? 1 : 0,
                "时区:设备 " + r.deviceTimezone + " / 出口 "
                        + (r.ipTimezone.length() > 0 ? r.ipTimezone : "未知")
                        + (r.tzMismatch
                                ? (r.travelMode
                                        ? "(不一致,差旅模式忽略)"
                                        : "(不一致)") : ""), ACT_NONE));
        // 5 SIM
        if (r.simCountry.length() == 0) {
            items.add(new CheckItem(1, "SIM 国家:未知(无 SIM 或读不到)",
                    ACT_NONE));
        } else {
            items.add(new CheckItem(
                    r.simMismatch && !r.travelMode ? 1 : 0,
                    "SIM 国家:" + r.simCountry + " / 出口 "
                            + r.countryCode
                            + (r.simMismatch && r.travelMode
                                    ? "(差旅模式忽略)" : ""),
                    ACT_NONE));
        }
        // 6 DNS
        items.add(!r.dnsChecked
                ? new CheckItem(1, "DNS:未检测", ACT_REPAIR)
                : r.dnsOk ? new CheckItem(0, "DNS 解析 muse.ai:成功",
                        ACT_NONE)
                : new CheckItem(2, "DNS 解析 muse.ai:失败", ACT_REPAIR));
        // 6b v23 DNS 解析器 / UDP 出口一致性
        items.add(new CheckItem(r.dnsBlock ? 2 : r.dnsMismatch ? 1 : 0,
                "DNS 解析器:" + (r.dnsServers.length() > 0
                        ? r.dnsServers : "未知")
                        + (r.dnsBlock ? "(不支持地区,拦截)"
                                : r.dnsMismatch ? "(与出口不同国,仅提示)"
                                        : ""), ACT_NONE));
        items.add(new CheckItem(r.udpMismatch ? 2 : r.udpOk ? 0 : 1,
                "UDP 出口(STUN):" + (r.udpOk ? r.udpIp
                        : "未取到,UDP 受限仅提示")
                        + (r.udpMismatch ? "(与 TCP 不同国,拦截)" : ""),
                ACT_NONE));
        if (r.cgnatLocal || r.homeRouting) {
            items.add(new CheckItem(1,
                    (r.cgnatLocal ? "本地 CGNAT(运营商级 NAT) " : "")
                            + (r.homeRouting
                                    ? "漫游疑似 Home Routing 回母国" : ""),
                    ACT_NONE));
        }
        // 7 跳变
        items.add(r.jumpHold
                ? new CheckItem(2, "国家跳变拦截中(24h 跳变 "
                        + r.jumps24h + " 次)", ACT_NONE)
                : r.jumps24h > 0
                ? new CheckItem(1, "24h 出口国家跳变 " + r.jumps24h
                        + " 次(建议固定出口)", ACT_NONE)
                : new CheckItem(0, "出口国家稳定(24h 无跳变)", ACT_NONE));
        // 8 常驻服务
        boolean svcEnabled = KeepAlive.serviceEnabled(this);
        boolean svcRunning = RegionCheckService.isRunning();
        items.add(svcRunning
                ? new CheckItem(0, "常驻服务:运行中", ACT_NONE)
                : svcEnabled
                ? new CheckItem(2, "常驻服务:已开启但未运行(点此一键恢复)",
                        ACT_REPAIR)
                : new CheckItem(1, "常驻服务:未开启(点此开启)", ACT_REPAIR));
        // 9 无障碍
        items.add(accessibilityEnabled()
                ? new CheckItem(0, "无障碍拦截:已开启", ACT_NONE)
                : new CheckItem(2, "无障碍拦截:未开启(点此去开启)",
                        ACT_ACCESSIBILITY));
        // 10 通知
        items.add(notificationsEnabled()
                ? new CheckItem(0, "通知权限:已开启", ACT_NONE)
                : new CheckItem(2, "通知权限:未开启(点此申请)",
                        ACT_NOTIFICATION));
        // 11 电池白名单
        items.add(batteryWhitelisted()
                ? new CheckItem(0, "电池优化白名单:已加入", ACT_NONE)
                : new CheckItem(1, "电池优化白名单:未加入(点此加入)",
                        ACT_BATTERY));
        // 12 自启动(无法程序检测)
        items.add(new CheckItem(3,
                "自启动:需手动确认(小米,点此去开)", ACT_AUTOSTART));
        items.add(new CheckItem(3,
                "省电策略无限制+锁后台任务:需手动确认(点此去设)",
                ACT_POWER));
        // 13 心跳
        long hb = KeepAlive.lastHeartbeatMs(this);
        if (hb <= 0) {
            items.add(new CheckItem(1, "心跳:无记录", ACT_REPAIR));
        } else {
            long mins = (System.currentTimeMillis() - hb) / 60000L;
            items.add(new CheckItem(mins <= 10 ? 0 : 2,
                    "心跳:" + mins + " 分钟前("
                            + KeepAlive.lastHeartbeatSource(this) + ")"
                            + (mins > 10 ? ",常驻可能被杀" : ""),
                    mins > 10 ? ACT_REPAIR : ACT_NONE));
        }
        // 14 拦截目标
        int targets = RegionChecker.getTargets(this).size();
        items.add(targets > 0
                ? new CheckItem(0, "拦截目标应用:" + targets + " 个",
                        ACT_TARGETS)
                : new CheckItem(1, "拦截目标应用:未选择(点此选择)",
                        ACT_TARGETS));
        // 15 本检测应用 VPN;不据此推断 Muse 应用路由
        if (r.vpnTransport) {
            items.add(new CheckItem(0, "本检测应用 VPN:在线", ACT_NONE));
        } else if (r.vpnDown) {
            items.add(new CheckItem(2,
                    "本检测应用 VPN:未走(已要求,已拦截)", ACT_REPAIR));
        } else if (r.vpnBaselineSeen) {
            items.add(new CheckItem(1,
                    "本检测应用 VPN:未走(平时走 VPN,只提示;"
                            + "路由器代理可忽略)", ACT_NONE));
        } else {
            items.add(new CheckItem(0,
                    "本检测应用 VPN:未检测到(未要求)", ACT_NONE));
        }
        // 16 v7 多域名出口一致性
        if (r.domainBlock) {
            items.add(new CheckItem(2,
                    "muse.ai 落点与出口不一致(疑似分流,已拦截)",
                    ACT_NONE));
        } else if (r.museColo.length() > 0) {
            boolean coloDiff = r.museColoCountry.length() > 0
                    && r.countryCode.length() > 0
                    && !r.museColoCountry.equalsIgnoreCase(
                            r.countryCode);
            items.add(new CheckItem(coloDiff ? 1 : 0,
                    "muse.ai 机房:" + r.museColo
                            + (r.museColoCountry.length() > 0
                                    ? "(" + r.museColoCountry + ")"
                                    : "")
                            + (coloDiff ? ",与出口国家不同"
                                    + "(CDN 就近调度常见)" : "")
                            + (r.museResolvedCountry.length() > 0
                                    ? ";解析 IP 国家 "
                                            + r.museResolvedCountry
                                            + "(CDN 粗检)" : ""),
                    ACT_NONE));
        } else {
            items.add(new CheckItem(1,
                    "muse.ai 机房:未取到 cf-ray,无法核对落点",
                    ACT_NONE));
        }
        // 17 v7 系统语言
        items.add(new CheckItem(r.localeMismatch ? 1 : 0,
                "系统语言:" + r.localeTag
                        + (r.localeMismatch
                                ? "(与出口国家常用语言不符,只提示)"
                                : ""), ACT_NONE));
        // 18 v7 系统代理
        items.add(r.systemProxy.length() > 0
                ? new CheckItem(1, "系统代理:" + r.systemProxy
                        + "(确认与预期出口一致)", ACT_NONE)
                : new CheckItem(0, "系统代理:无", ACT_NONE));
        // 19 v7 ASN/IP 类型突变
        if (r.asnTypeMutation) {
            items.add(new CheckItem(r.mutationBlock ? 2 : 1,
                    "IP 类型突变:" + r.prevConnType + "→"
                            + r.connType + "(" + r.asn + ")"
                            + (r.mutationBlock
                                    ? ",叠加跳变已拦截" : ",已告警"),
                    ACT_NONE));
        } else {
            items.add(new CheckItem(0, "IP 类型稳定:"
                    + (r.connType.length() > 0 ? r.connType : "未知")
                    + "(" + r.asn + ")", ACT_NONE));
        }
        // 20 v7 通知渠道
        java.util.List<String> disabledCh =
                Notifications.disabledChannels(this);
        items.add(disabledCh.isEmpty()
                ? new CheckItem(0, "通知渠道:全部开启", ACT_NONE)
                : new CheckItem(2, "通知渠道被关:"
                        + disabledCh.toString()
                        + "(常驻/警告不可见,点此去开)",
                        ACT_NOTIF_CHANNEL));
        // 21 WebRTC 提示(应用层测不了浏览器泄漏)
        items.add(new CheckItem(3,
                "浏览器 WebRTC 泄漏:应用内测不了,请在浏览器自查"
                        + "(关 WebRTC 或用支持的浏览器)", ACT_NONE));
        // 22 v8 漫游/差旅/软过期/工作资料/HyperOS
        items.add(new CheckItem(0, "移动网络:"
                + (r.roaming == 1 ? "漫游中(跳变检测放宽)"
                        : r.roaming == 0 ? "未漫游" : "未知")
                + " SIM MCC " + (r.simMcc.length() > 0 ? r.simMcc : "未知")
                + " / 网络 MCC "
                + (r.networkMcc.length() > 0 ? r.networkMcc : "未知"),
                ACT_NONE));
        items.add(r.travelMode
                ? new CheckItem(1, "差旅模式:开(锁定只通知不拦截,"
                        + "不支持区域红灯仍拦截)", ACT_NONE)
                : new CheckItem(0, "差旅模式:关", ACT_NONE));
        items.add(RegionChecker.softStale(this)
                ? new CheckItem(1,
                        "状态过期处理:软过期(超 30 分钟无结果放行)",
                        ACT_NONE)
                : new CheckItem(0, "状态过期处理:严格拦截", ACT_NONE));
        items.add(TargetStopper.enabled(this)
                ? new CheckItem(0,
                        "状态异常强停目标应用:开(红/黄自动停止,"
                                + "非系统级强停,不清登录数据)",
                        ACT_NONE)
                : new CheckItem(1,
                        "状态异常强停目标应用:关(只拦截提醒,"
                                + "目标留在后台保持会话)",
                        ACT_NONE));
        items.add(RegionChecker.openRecheck(this)
                ? new CheckItem(0,
                        "打开前实时检查:开(点打开先全新检测,绿灯才启动,"
                                + "18 秒超时按黄灯不打开)",
                        ACT_NONE)
                : new CheckItem(1,
                        "打开前实时检查:关(按缓存结论打开)",
                        ACT_NONE));
        items.add(RegionChecker.fastMonitor(this)
                ? new CheckItem(0,
                        "前台加密监测:开(Muse 前台每 30 秒轻量探测+5 分钟全量,"
                                + "出错立即关闭;离开恢复 5 分钟)",
                        ACT_NONE)
                : new CheckItem(1,
                        "前台加密监测:关(出错最迟 5 分钟才关闭)",
                        ACT_NONE));
        items.add(RegionChecker.screenOffStop(this)
                ? (RegionCheckService.isRunning()
                        ? new CheckItem(0,
                                "息屏自动关闭 Muse:开(息屏即强停,"
                                        + "静默通知留痕;差旅模式下"
                                        + "照常执行)",
                                ACT_NONE)
                        : new CheckItem(1,
                                "息屏自动关闭 Muse:开,但常驻服务"
                                        + "未运行,只能靠兜底链唤醒后"
                                        + "补查(可能延迟)",
                                ACT_NONE))
                : new CheckItem(1,
                        "息屏自动关闭 Muse:关(息屏后留在后台"
                                + "保持会话)",
                        ACT_NONE));
        items.add(CacheGuide.enabled(this)
                ? new CheckItem(0,
                        "异常时提醒清理缓存:开(红/黄提醒一次,引导去"
                                + "Muse 应用信息页手动清缓存;"
                                + "无 root 不能自动清,清缓存通常保留登录)",
                        ACT_NONE)
                : new CheckItem(1,
                        "异常时提醒清理缓存:关(异常时不提醒;"
                                + "主界面按钮仍可手动引导)",
                        ACT_NONE));
        items.add(new CheckItem(
                NetAccess.monitorOnly(this) ? 1 : 0,
                "联网全关仅监测:" + (NetAccess.enabled(this)
                        ? "开" : "关") + ";" + NetAccess.modeText(this)
                        + "(判定来源:手动标记,系统无接口自动读取"
                        + "其他应用联网开关;标记与实际不符会漏提醒)",
                ACT_NONE));
        if (hasWorkProfile()) {
            items.add(new CheckItem(1,
                    "检测到工作资料:无障碍拦截可能不覆盖工作资料里的"
                            + "应用,请勿在工作资料里登录 Muse",
                    ACT_NONE));
        }
        items.add(new CheckItem(3,
                "关闭锁屏后清理内存(HyperOS,点此去设)",
                ACT_HYPEROS_LOCK));
        items.add(new CheckItem(3,
                "允许后台弹出界面(HyperOS,点此去设)",
                ACT_HYPEROS_POPUP));
        // 23 v22 保活诊断:待机分桶 + 上次退出原因
        items.add(new CheckItem(KeepAlive.standbyLevel(this),
                KeepAlive.standbyText(this),
                KeepAlive.standbyLevel(this) > 0
                        ? ACT_POWER : ACT_NONE));
        items.add(new CheckItem(KeepAlive.lastExitLevel(this),
                KeepAlive.lastExitText(this),
                KeepAlive.lastExitLevel(this) > 0
                        ? ACT_AUTOSTART : ACT_NONE));
        // 24 区域结论
        items.add(new CheckItem(
                r.state == RegionChecker.STATE_GREEN ? 0
                        : r.state == RegionChecker.STATE_RED ? 2 : 1,
                "区域结论:" + r.stateText(), ACT_NONE));
        return items;
    }

    private void buildSelfCheck(RegionChecker.Result r) {
        List<CheckItem> items = collectItems(r);
        int green = 0, yellow = 0, red = 0, manual = 0;
        selfCheckList.removeAllViews();
        StringBuilder text = new StringBuilder();
        text.append("Muse 登录区域确认 v" + appVersionName() + " 自检 ")
                .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        Locale.CHINA).format(new Date()))
                .append("\n出口:").append(r.country)
                .append("(").append(r.countryCode).append(") IP ")
                .append(RegionChecker.maskIp(r.ip))
                .append(" ").append(r.asn).append("\n");
        for (final CheckItem item : items) {
            if (item.level == 0) green++;
            else if (item.level == 2) red++;
            else if (item.level == 3) manual++;
            else yellow++;
            text.append(item.dot()).append(" ").append(item.text)
                    .append("\n");
            TextView row = new TextView(this);
            row.setText(item.dot() + " " + item.text
                    + (item.action != ACT_NONE ? "  ›" : ""));
            row.setTextSize(14);
            row.setTextColor(C_TEXT);
            row.setPadding(dp(8), dp(10), dp(8), dp(10));
            if (item.action != ACT_NONE) {
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        performAction(item.action);
                    }
                });
            }
            selfCheckList.addView(row);
        }
        String verdict = red > 0 ? "有红项,先处理再登录"
                : yellow > 0 ? "有黄项,建议处理"
                : "全部正常";
        selfCheckSummary.setText("自检结果:🟢" + green + " 🟡" + yellow
                + " 🔴" + red + " ⬜手动确认" + manual + " —— " + verdict);
        text.append("汇总:绿").append(green).append(" 黄").append(yellow)
                .append(" 红").append(red).append(" 手动确认")
                .append(manual).append(" —— ").append(verdict);
        text.append("\n拦截记录:\n")
                .append(RegionChecker.blockLogText(this));
        lastSelfCheckText = text.toString();
        refreshKeepAlive();
    }

    private void copySelfCheck() {
        if (lastSelfCheckText.length() == 0) {
            Toast.makeText(this, "先点「一键自检」", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        ClipboardManager cm = (ClipboardManager)
                getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("selfcheck",
                    lastSelfCheckText));
            Toast.makeText(this, "自检结果已复制(IP 已脱敏)",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void performAction(int action) {
        switch (action) {
            case ACT_LOCK: lockCurrentCountry(); break;
            case ACT_REPAIR: runRepair(); break;
            case ACT_ACCESSIBILITY:
                showAccessibilityGuide();
                break;
            case ACT_NOTIFICATION:
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(
                                Manifest.permission.POST_NOTIFICATIONS)
                                != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{
                            Manifest.permission.POST_NOTIFICATIONS}, 1);
                } else {
                    awaitingManualReturn = true;
                    try {
                        Intent i = new Intent(
                                Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE,
                                getPackageName());
                        startActivity(i);
                    } catch (Exception e) {
                        openAppDetails("在应用详情里打开通知");
                    }
                }
                break;
            case ACT_BATTERY:
                awaitingManualReturn = true;
                requestBatteryWhitelist();
                break;
            case ACT_AUTOSTART:
                awaitingManualReturn = true;
                openMiuiAutostart();
                break;
            case ACT_POWER:
                awaitingManualReturn = true;
                openMiuiPowerSave();
                break;
            case ACT_TARGETS: pickTargetApps(); break;
            case ACT_NOTIF_CHANNEL:
                awaitingManualReturn = true;
                try {
                    String chId = Notifications
                            .firstDisabledChannelId(this);
                    Intent i;
                    if (chId.length() > 0) {
                        i = new Intent(Settings
                                .ACTION_CHANNEL_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE,
                                getPackageName());
                        i.putExtra(Settings.EXTRA_CHANNEL_ID, chId);
                    } else {
                        i = new Intent(Settings
                                .ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE,
                                getPackageName());
                    }
                    startActivity(i);
                    Toast.makeText(this,
                            "打开被关的通知渠道,回来自动复检",
                            Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    openAppDetails("在应用详情→通知里打开全部渠道");
                }
                break;
            case ACT_HYPEROS_LOCK:
                awaitingManualReturn = true;
                openMiuiPermCenter("关闭「锁屏后清理内存」:"
                        + "设置→省电与电池/锁屏后清理内存,选「从不」");
                break;
            case ACT_HYPEROS_POPUP:
                awaitingManualReturn = true;
                openMiuiPermCenter("允许「后台弹出界面」:"
                        + "应用权限→后台弹出界面→允许");
                break;
            case ACT_BROWSERS: pickBrowsers(); break;
            default: break;
        }
    }

    /** 小米权限管理页;打不开退应用详情。 */
    private void openMiuiPermCenter(String hint) {
        try {
            Intent intent = new Intent();
            intent.setClassName("com.miui.securitycenter",
                    "com.miui.permcenter.permissions."
                            + "PermissionsEditorActivity");
            intent.putExtra("extra_pkgname", getPackageName());
            startActivity(intent);
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            openAppDetails(hint);
        }
    }

    private boolean hasWorkProfile() {
        try {
            UserManager um = (UserManager)
                    getSystemService(Context.USER_SERVICE);
            return um != null && um.getUserProfiles().size() > 1;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- v8 差旅模式 / 软过期 / 拦截记录 ----------
    private void refreshTravelButton() {
        if (travelButton == null) return;
        long until = RegionChecker.travelUntil(this);
        travelButton.setText(until > 0
                ? "差旅模式:开（至 " + new SimpleDateFormat(
                        "MM-dd HH:mm", Locale.CHINA)
                        .format(new Date(until)) + " 自动关）"
                : "差旅模式:关（开启 24 小时）");
    }

    private void toggleTravelMode() {
        if (RegionChecker.travelMode(this)) {
            RegionChecker.setTravelMode(this, false);
            refreshTravelButton();
            refreshHistory();
            Toast.makeText(this, "差旅模式已关闭,锁定恢复拦截",
                    Toast.LENGTH_LONG).show();
            startCheck();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("开启差旅模式（24 小时）?")
                .setMessage("期间:时区/SIM/语言不一致不警告;"
                        + "出口偏离锁定国家只通知不拦截。"
                        + "不支持区域的红灯仍然拦截。"
                        + "24 小时后自动关闭,开关记入检测历史。")
                .setPositiveButton("开启",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setTravelMode(
                                        MainActivity.this, true);
                                refreshTravelButton();
                                refreshHistory();
                                startCheck();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshSoftStaleButton() {
        if (softStaleButton == null) return;
        softStaleButton.setText(RegionChecker.softStale(this)
                ? "状态过期处理:软过期（超30分钟无结果放行）"
                : "状态过期处理:严格拦截（默认）");
    }

    private void toggleSoftStale() {
        if (RegionChecker.softStale(this)) {
            RegionChecker.setSoftStale(this, false);
            refreshSoftStaleButton();
            Toast.makeText(this, "已恢复严格拦截", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("开启软过期?")
                .setMessage("风险:状态过期后先拦截并自动重检;"
                        + "若超过 30 分钟仍无检测结果,将按上次的"
                        + "绿色结论放行并通知。这期间出口可能已变化,"
                        + "存在在不支持区域打开 Muse 的风险。"
                        + "默认严格拦截更安全。")
                .setPositiveButton("我知道风险,开启",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                RegionChecker.setSoftStale(
                                        MainActivity.this, true);
                                refreshSoftStaleButton();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- v9 状态异常强停目标应用(默认开) ----------
    private void refreshForceStopButton() {
        if (forceStopButton == null) return;
        forceStopButton.setText(TargetStopper.enabled(this)
                ? "状态异常时强行停止目标应用:开（默认）"
                : "状态异常时强行停止目标应用:关（只拦截提醒）");
    }

    private void toggleForceStop() {
        if (!TargetStopper.enabled(this)) {
            TargetStopper.setEnabled(this, true);
            refreshForceStopButton();
            Toast.makeText(this,
                    "已开启:状态变红/黄时自动停止拦截目标应用",
                    Toast.LENGTH_LONG).show();
            // 当前已是异常状态则立即执行一次
            TargetStopper.stopNowIfAbnormal(this);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("关闭状态异常强停?")
                .setMessage("关闭后状态变红/黄时只拦截打开并通知,"
                        + "目标应用会留在后台保持登录会话,"
                        + "不再自动停止。确定关闭?")
                .setPositiveButton("确定关闭",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                TargetStopper.setEnabled(
                                        MainActivity.this, false);
                                refreshForceStopButton();
                                Toast.makeText(MainActivity.this,
                                        "已关闭强停,只拦截提醒",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showBlockLog() {
        final java.util.List<String[]> rows =
                RegionChecker.blockLog(this);
        if (rows.isEmpty()) {
            Toast.makeText(this, "暂无拦截记录", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        CharSequence[] labels = new CharSequence[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            String[] f = rows.get(i);
            long ts = 0;
            try { ts = Long.parseLong(f[0]); } catch (Exception ignored) {}
            labels[i] = new SimpleDateFormat("MM-dd HH:mm:ss",
                    Locale.CHINA).format(new Date(ts))
                    + " " + f[1] + "\n国家:"
                    + (f[2].length() > 0 ? f[2] : "未知")
                    + " ASN:" + (f[3].length() > 0 ? f[3] : "未知")
                    + " " + labelForPkg(f[4])
                    + ("1".equals(f[5]) ? " [已标误报]" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("拦截记录(点一条标记误报)")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d,
                                        final int which) {
                        if ("1".equals(rows.get(which)[5])) return;
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("标记为误报?")
                                .setMessage(labels[which]
                                        + "\n误报标记会包含在导出/"
                                        + "自检复制里,方便调权。")
                                .setPositiveButton("这是误报",
                                        new DialogInterface
                                                .OnClickListener() {
                                            @Override
                                            public void onClick(
                                                    DialogInterface dd,
                                                    int w) {
                                                RegionChecker
                                                        .markBlockFalsePositive(
                                                                MainActivity.this,
                                                                which);
                                                Toast.makeText(
                                                        MainActivity.this,
                                                        "已标记误报",
                                                        Toast.LENGTH_SHORT)
                                                        .show();
                                            }
                                        })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 建议把常用浏览器加入拦截目标(用户勾选,不强制)。 */
    private void pickBrowsers() {
        Intent query = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://example.com/"));
        query.addCategory(Intent.CATEGORY_BROWSABLE);
        final List<String> labels = new ArrayList<String>();
        final List<String> pkgs = new ArrayList<String>();
        try {
            for (ResolveInfo info : getPackageManager()
                    .queryIntentActivities(query, 0)) {
                String pkg = info.activityInfo.packageName;
                if (pkg.equals(getPackageName())
                        || pkgs.contains(pkg)) continue;
                pkgs.add(pkg);
                labels.add(info.loadLabel(getPackageManager())
                        + "\n" + pkg);
            }
        } catch (Exception ignored) {
        }
        if (pkgs.isEmpty()) {
            Toast.makeText(this, "没找到浏览器应用",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final Set<String> selected = RegionChecker.getTargets(this);
        final boolean[] checked = new boolean[pkgs.size()];
        for (int i = 0; i < pkgs.size(); i++) {
            checked[i] = selected.contains(pkgs.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("把常用浏览器加入拦截目标?")
                .setMessage("在浏览器里登录 Muse 同样受区域影响,"
                        + "建议勾选常用浏览器(不强制)。")
                .setMultiChoiceItems(labels.toArray(new CharSequence[0]),
                        checked,
                        new DialogInterface.OnMultiChoiceClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int which,
                                                boolean isChecked) {
                                if (isChecked) {
                                    selected.add(pkgs.get(which));
                                } else {
                                    selected.remove(pkgs.get(which));
                                }
                            }
                        })
                .setPositiveButton("保存",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d,
                                                int which) {
                                RegionChecker.setTargets(
                                        MainActivity.this,
                                        new HashSet<String>(selected));
                                refreshTargetText();
                            }
                        })
                .setNegativeButton("跳过", null)
                .show();
    }

    // ---------- v6 一键恢复(自愈) ----------
    private void runRepair() {
        repairDone.clear();
        manualQueue.clear();
        // 1) 常驻服务:未运行则拉起;运行中则重注册广播/回调
        boolean wasRunning = RegionCheckService.isRunning();
        try {
            Intent service = new Intent(this, RegionCheckService.class);
            if (wasRunning) {
                service.setAction(RegionCheckService.ACTION_REREGISTER);
                startService(service);
                repairDone.add("重新注册网络回调与解锁广播");
            } else {
                startForegroundService(service);
                repairDone.add("重启常驻前台服务");
            }
        } catch (Exception e) {
            repairDone.add("常驻服务拉起失败:" + e.getClass()
                    .getSimpleName());
        }
        // 2) 兜底链补排(job + 闹钟),并标记常驻开启
        KeepAlive.setServiceEnabled(this, true);
        KeepAlive.scheduleAll(this);
        repairDone.add("补排 JobScheduler 周期任务与闹钟兜底链");
        // 3) 心跳刷新
        KeepAlive.heartbeat(this, "repair");
        repairDone.add("刷新心跳");
        // 4) 程序做不了的,排队引导
        if (!accessibilityEnabled()) manualQueue.add(ACT_ACCESSIBILITY);
        if (!notificationsEnabled()) manualQueue.add(ACT_NOTIFICATION);
        if (!Notifications.disabledChannels(this).isEmpty()) {
            manualQueue.add(ACT_NOTIF_CHANNEL);
        }
        if (!batteryWhitelisted()) manualQueue.add(ACT_BATTERY);
        if (RegionChecker.getTargets(this).isEmpty()) {
            manualQueue.add(ACT_TARGETS);
        }
        if (RegionChecker.lockCode(this).length() == 0) {
            manualQueue.add(ACT_LOCK);
        }
        manualQueue.add(ACT_AUTOSTART);
        manualQueue.add(ACT_HYPEROS_LOCK);
        manualQueue.add(ACT_HYPEROS_POPUP);
        // 5) 立即重检,完成后出修复报告+自检清单
        repairDone.add("立即重检区域");
        pendingSelfCheck = true;
        pendingRepairReport = true;
        selfCheckSummary.setText("一键恢复执行中,正在重检…");
        refreshServiceButton();
        if (!checking) startCheck();
        else Toast.makeText(this, "检测进行中,完成后出修复报告",
                Toast.LENGTH_SHORT).show();
    }

    private String manualLabel(int action) {
        switch (action) {
            case ACT_ACCESSIBILITY: return "开启无障碍「Muse 区域拦截」";
            case ACT_NOTIFICATION: return "开启通知权限";
            case ACT_NOTIF_CHANNEL: return "打开被关的通知渠道";
            case ACT_BATTERY: return "加入电池优化白名单";
            case ACT_TARGETS: return "选择拦截目标应用";
            case ACT_LOCK: return "锁定常用出口国家";
            case ACT_AUTOSTART: return "确认小米自启动已开(手动)";
            case ACT_POWER: return "省电策略无限制(手动)";
            case ACT_HYPEROS_LOCK: return "关闭锁屏后清理内存(HyperOS)";
            case ACT_HYPEROS_POPUP: return "允许后台弹出界面(HyperOS)";
            case ACT_BROWSERS: return "把常用浏览器加入拦截目标(建议)";
            default: return "手动确认";
        }
    }

    private void showRepairReport(RegionChecker.Result r) {
        StringBuilder sb = new StringBuilder("已自动修复:\n");
        for (String d : repairDone) sb.append("✅ ").append(d).append("\n");
        sb.append("\n当前结论:").append(r.stateText()).append("\n");
        if (manualQueue.isEmpty()) {
            sb.append("\n没有需要手动处理的项。");
        } else {
            sb.append("\n还差手动处理 ").append(manualQueue.size())
                    .append(" 项:\n");
            for (int a : manualQueue) {
                sb.append("⬜ ").append(manualLabel(a)).append("\n");
            }
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("一键恢复报告")
                .setMessage(sb.toString().trim())
                .setNegativeButton("知道了", null);
        if (!manualQueue.isEmpty()) {
            b.setPositiveButton("逐项去处理",
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            guideNextManual();
                        }
                    });
        }
        b.show();
    }

    private void guideNextManual() {
        if (manualQueue.isEmpty()) {
            Toast.makeText(this, "手动项处理完,自动复检",
                    Toast.LENGTH_SHORT).show();
            runSelfCheck();
            return;
        }
        int action = manualQueue.remove(0);
        Toast.makeText(this, "处理:" + manualLabel(action)
                + "(还剩 " + manualQueue.size() + " 项)",
                Toast.LENGTH_LONG).show();
        performAction(action);
        // 弹窗类动作(选目标/锁定)不会离开应用,直接续下一项
        if (action == ACT_TARGETS || action == ACT_LOCK
                || action == ACT_BROWSERS) {
            awaitingManualReturn = false;
            new android.os.Handler(getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override public void run() {
                            continueManualGuide();
                        }
                    }, 800);
        }
    }

    private void continueManualGuide() {
        // 从设置页回来:先复检,再问是否继续下一项
        if (manualQueue.isEmpty()) {
            runSelfCheck();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("继续处理下一项?")
                .setMessage("还剩 " + manualQueue.size() + " 项:"
                        + manualLabel(manualQueue.get(0)))
                .setPositiveButton("继续",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                guideNextManual();
                            }
                        })
                .setNegativeButton("先复检",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                manualQueue.clear();
                                runSelfCheck();
                            }
                        })
                .show();
    }

    // ---------- v6 设置备份 / 恢复(JSON,无密钥) ----------
    private JSONObject currentSettings() {
        try {
            JSONObject settings = new JSONObject();
            settings.put("lock_country_code",
                    RegionChecker.lockCode(this));
            settings.put("lock_country_name",
                    RegionChecker.lockName(this));
            settings.put("strict_mode", RegionChecker.strictMode(this));
            settings.put("lock_asns", RegionChecker.lockAsns(this));
            settings.put("require_vpn", RegionChecker.requireVpn(this));
            settings.put("soft_stale", RegionChecker.softStale(this));
            settings.put("force_stop_targets",
                    TargetStopper.enabled(this));
            settings.put("open_chrome_first",
                    RegionChecker.openChromeFirst(this));
            settings.put("muse_pkg",
                    RegionChecker.manualMusePkg(this));
            settings.put("open_recheck",
                    RegionChecker.openRecheck(this));
            settings.put("fast_monitor",
                    RegionChecker.fastMonitor(this));
            settings.put("screen_off_stop",
                    RegionChecker.screenOffStop(this));
            settings.put("cache_guide", CacheGuide.enabled(this));
            settings.put("monitor_only_when_off",
                    NetAccess.enabled(this));
            settings.put("muse_net_manual_off",
                    NetAccess.manualAllOff(this));
            settings.put("service_enabled",
                    KeepAlive.serviceEnabled(this));
            JSONArray targets = new JSONArray();
            List<String> sorted = new ArrayList<String>(
                    RegionChecker.getTargets(this));
            Collections.sort(sorted);
            for (String t : sorted) targets.put(t);
            settings.put("target_pkgs", targets);
            return settings;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private String appVersionName() {
        try {
            String version = getPackageManager().getPackageInfo(
                    getPackageName(), 0).versionName;
            return version != null ? version : "unknown";
        } catch (Exception error) {
            return "unknown";
        }
    }

    private String settingsJson() {
        try {
            JSONObject settings = currentSettings();
            JSONObject root = new JSONObject();
            root.put("app", "MuseRegionCheck");
            root.put("package", getPackageName());
            root.put("schema", 1);
            root.put("app_version", appVersionName());
            root.put("exported_at", new SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                    .format(new Date()));
            root.put("settings", settings);
            return root.toString(2);
        } catch (Exception e) {
            return "";
        }
    }

    private void exportSettings() {
        final String json = settingsJson();
        if (json.length() == 0) {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("导出设置备份")
                .setMessage("包含:锁定国家、拦截目标、严格模式、常驻开关、"
                        + "要求本检测应用走 VPN、打开方式、手动指定 Muse 应用、"
                        + "打开前实时检查、前台加密监测、"
                        + "息屏自动关闭、异常提醒清缓存、"
                        + "联网全关仅监测及手动标记。"
                        + "不含拦截日志或任何密钥。")
                .setPositiveButton("保存为文件",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                Intent i = new Intent(
                                        Intent.ACTION_CREATE_DOCUMENT);
                                i.addCategory(Intent.CATEGORY_OPENABLE);
                                i.setType("application/json");
                                i.putExtra(Intent.EXTRA_TITLE,
                                        "muse-region-check-settings.json");
                                try {
                                    startActivityForResult(i,
                                            REQ_EXPORT_DOC);
                                } catch (Exception e) {
                                    Toast.makeText(MainActivity.this,
                                            "打不开文件选择器",
                                            Toast.LENGTH_SHORT).show();
                                }
                            }
                        })
                .setNeutralButton("系统分享",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                Intent i = new Intent(Intent.ACTION_SEND);
                                i.setType("text/plain");
                                i.putExtra(Intent.EXTRA_SUBJECT,
                                        "MuseRegionCheck 设置备份");
                                i.putExtra(Intent.EXTRA_TEXT, json);
                                startActivity(Intent.createChooser(i,
                                        "分享设置备份"));
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void importSettings() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        try {
            startActivityForResult(i, REQ_IMPORT_DOC);
        } catch (Exception e) {
            Toast.makeText(this, "打不开文件选择器", Toast.LENGTH_SHORT)
                    .show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_DOC) {
            try {
                OutputStream out = getContentResolver()
                        .openOutputStream(uri, "wt");
                if (out == null) throw new Exception("no stream");
                out.write(settingsJson().getBytes("UTF-8"));
                out.close();
                Toast.makeText(this, "设置备份已保存", Toast.LENGTH_LONG)
                        .show();
            } catch (Exception e) {
                Toast.makeText(this, "保存失败:" + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_IMPORT_DOC) {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("no stream");
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try {
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > 200000) {
                            throw new Exception("备份文件过大(上限 200000 字节)");
                        }
                        bytes.write(buf, 0, n);
                    }
                } finally {
                    in.close();
                }
                applyImportedSettings(new String(bytes.toByteArray(), "UTF-8"));
            } catch (Exception e) {
                Toast.makeText(this, "导入失败:" + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private void applyImportedSettings(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        String backupPackage = root.optString("package", "");
        // 当前 applicationId 为全小写;同时保留跨应用拒绝与
        // .MuseRegionCheck 等价后缀校验,避免相似后缀的无关包被接受。
        if (!getPackageName().equals(backupPackage)
                || !backupPackage.toLowerCase(Locale.US)
                        .endsWith(".museregioncheck")) {
            throw new Exception("不是本应用的设置备份(package 不符)");
        }
        int schema = root.optInt("schema", 0);
        if (schema < 1 || schema > 1) {
            throw new Exception("不支持的备份版本 schema=" + schema);
        }
        JSONObject settings = root.optJSONObject("settings");
        if (settings == null) throw new Exception("备份缺少 settings");
        String code = settings.optString("lock_country_code", "")
                .toUpperCase(Locale.US);
        String name = settings.optString("lock_country_name", "");
        if (code.length() > 0 && !code.matches("[A-Z]{2}")) {
            throw new Exception("锁定国家代码不合法:" + code);
        }
        Set<String> targets = new HashSet<String>();
        JSONArray arr = settings.optJSONArray("target_pkgs");
        if (arr != null) {
            for (int i = 0; i < arr.length() && targets.size() < 50; i++) {
                String pkg = arr.optString(i, "");
                if (pkg.matches("[A-Za-z0-9_.]+")
                        && !pkg.equals(getPackageName())) {
                    targets.add(pkg);
                }
            }
        }
        // 所有解析与校验完成后、首次修改设置前保存当前快照。
        saveSnapshot("导入设置前");
        RegionChecker.setLockAsns(this,
                settings.optString("lock_asns", ""));
        RegionChecker.setSoftStale(this,
                settings.optBoolean("soft_stale", false));
        refreshSoftStaleButton();
        refreshForceStopButton();
        applySettings(code, name, targets,
                settings.optBoolean("strict_mode", false),
                settings.optBoolean("service_enabled", false),
                settings.optBoolean("require_vpn", false),
                // 旧备份无此字段:按 jj 要求默认开
                settings.optBoolean("force_stop_targets", true),
                settings.optBoolean("open_chrome_first", false),
                settings.optString("muse_pkg", ""),
                // 旧备份无此二字段:默认开
                settings.optBoolean("open_recheck", true),
                settings.optBoolean("fast_monitor", true),
                // 旧备份无此字段:默认开
                settings.optBoolean("screen_off_stop", true),
                // 旧备份无此字段:默认开
                settings.optBoolean("cache_guide", true),
                settings.optBoolean("monitor_only_when_off", true),
                settings.optBoolean("muse_net_manual_off", false));
        Toast.makeText(this, "设置已恢复:锁定 "
                + (code.length() > 0 ? code : "无") + ",目标 "
                + targets.size() + " 个,正在重检", Toast.LENGTH_LONG)
                .show();
        runSelfCheck();
    }

    /** 应用一份设置(导入/快照恢复共用)。 */
    private void applySettings(String code, String name,
                               Set<String> targets, boolean strict,
                               boolean svc, boolean requireVpn,
                               boolean forceStop, boolean openChrome,
                               String musePkg, boolean openRecheck,
                               boolean fastMonitor,
                               boolean screenOffStop,
                               boolean cacheGuide,
                               boolean monitorOnlyWhenOff,
                               boolean museNetManualOff) {
        RegionChecker.setLock(this, code, name);
        RegionChecker.setTargets(this, targets);
        RegionChecker.setStrictMode(this, strict);
        RegionChecker.setRequireVpn(this, requireVpn);
        TargetStopper.setEnabled(this, forceStop);
        RegionChecker.setOpenChromeFirst(this, openChrome);
        RegionChecker.setOpenRecheck(this, openRecheck);
        RegionChecker.setFastMonitor(this, fastMonitor);
        RegionChecker.setScreenOffStop(this, screenOffStop);
        CacheGuide.setEnabled(this, cacheGuide);
        NetAccess.setManualAllOff(this, museNetManualOff);
        NetAccess.setEnabled(this, monitorOnlyWhenOff);
        RegionCheckService.refreshFastMode();
        RegionChecker.setManualMusePkg(this,
                musePkg != null && musePkg.matches("[A-Za-z0-9_.]+")
                        && !musePkg.equals(getPackageName())
                        ? musePkg : "");
        if (svc) {
            try {
                startForegroundService(
                        new Intent(this, RegionCheckService.class));
            } catch (Exception ignored) {
            }
            KeepAlive.setServiceEnabled(this, true);
        } else {
            stopService(new Intent(this, RegionCheckService.class));
            KeepAlive.setServiceEnabled(this, false);
        }
        refreshTargetText();
        refreshLockText();
        refreshStrictButton(); refreshAsnLockButton();
        refreshVpnButton();
        refreshTravelButton();
        refreshSoftStaleButton();
        refreshForceStopButton();
        refreshOpenRecheckButton();
        refreshFastMonitorButton();
        refreshScreenOffButton();
        refreshCacheGuideButton();
        refreshMonitorOnlyButtons();
        refreshOpenMode();
        refreshServiceButton();
        refreshKeepAlive();
    }

    // ---------- v6 一键设置 + 修改前快照 + 一键恢复 ----------
    /** 保存当前设置快照(最近 5 份,带时间戳与标签)。 */
    private void saveSnapshot(String label) {
        try {
            JSONArray arr = loadSnapshots();
            JSONObject snap = new JSONObject();
            snap.put("time", System.currentTimeMillis());
            snap.put("label", label);
            snap.put("settings", currentSettings());
            JSONArray out = new JSONArray();
            out.put(snap);
            for (int i = 0; i < arr.length() && out.length() < 5; i++) {
                out.put(arr.get(i));
            }
            RegionChecker.prefs(this).edit()
                    .putString(KEY_SNAPSHOTS, out.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private JSONArray loadSnapshots() {
        try {
            String raw = RegionChecker.prefs(this)
                    .getString(KEY_SNAPSHOTS, "");
            if (raw != null && raw.length() > 0) return new JSONArray(raw);
        } catch (Exception ignored) {
        }
        return new JSONArray();
    }

    private String snapshotLabel(JSONObject snap) {
        long t = snap.optLong("time", 0);
        String when = t > 0 ? new SimpleDateFormat("MM-dd HH:mm:ss",
                Locale.CHINA).format(new Date(t)) : "未知时间";
        JSONObject st = snap.optJSONObject("settings");
        String code = st != null
                ? st.optString("lock_country_code", "") : "";
        int targets = st != null && st.optJSONArray("target_pkgs") != null
                ? st.optJSONArray("target_pkgs").length() : 0;
        boolean svc = st != null && st.optBoolean("service_enabled", false);
        return when + " " + snap.optString("label", "")
                + "\n锁定:" + (code.length() > 0 ? code : "无")
                + " 目标:" + targets + " 个 常驻:" + (svc ? "开" : "关");
    }

    private void showSnapshots() {
        final JSONArray arr = loadSnapshots();
        if (arr.length() == 0) {
            Toast.makeText(this, "暂无修改前备份(点一键设置时自动保存)",
                    Toast.LENGTH_LONG).show();
            return;
        }
        CharSequence[] labels = new CharSequence[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            labels[i] = snapshotLabel(arr.optJSONObject(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("修改前备份(点一份恢复)")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        restoreSnapshot(arr.optJSONObject(which));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void restoreLatestSnapshot() {
        JSONArray arr = loadSnapshots();
        if (arr.length() == 0) {
            Toast.makeText(this, "暂无修改前备份,先点一次一键设置",
                    Toast.LENGTH_LONG).show();
            return;
        }
        restoreSnapshot(arr.optJSONObject(0));
    }

    /** 一键恢复:先存当前快照防误操作,再回滚到目标快照。 */
    private void restoreSnapshot(final JSONObject snap) {
        if (snap == null) return;
        new AlertDialog.Builder(this)
                .setTitle("一键恢复到修改前?")
                .setMessage(snapshotLabel(snap)
                        + "\n\n恢复前会先把当前设置也存一份快照。"
                        + "系统级开关(无障碍/通知/电池白名单/自启动)"
                        + "无法程序回滚,需手动关。")
                .setPositiveButton("恢复",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                saveSnapshot("恢复前");
                                JSONObject st = snap
                                        .optJSONObject("settings");
                                if (st == null) return;
                                Set<String> targets =
                                        new HashSet<String>();
                                JSONArray ta = st
                                        .optJSONArray("target_pkgs");
                                if (ta != null) {
                                    for (int i = 0; i < ta.length(); i++) {
                                        String pkg = ta.optString(i, "");
                                        if (pkg.length() > 0) {
                                            targets.add(pkg);
                                        }
                                    }
                                }
                                RegionChecker.setLockAsns(
                                        MainActivity.this,
                                        st.optString("lock_asns", ""));
                                RegionChecker.setSoftStale(
                                        MainActivity.this,
                                        st.optBoolean("soft_stale",
                                                false));
                                refreshSoftStaleButton();
                                applySettings(
                                        st.optString("lock_country_code",
                                                ""),
                                        st.optString("lock_country_name",
                                                ""),
                                        targets,
                                        st.optBoolean("strict_mode",
                                                false),
                                        st.optBoolean("service_enabled",
                                                false),
                                        st.optBoolean("require_vpn",
                                                false),
                                        st.optBoolean(
                                                "force_stop_targets",
                                                true),
                                        st.optBoolean(
                                                "open_chrome_first",
                                                false),
                                        st.optString("muse_pkg", ""),
                                        st.optBoolean("open_recheck",
                                                true),
                                        st.optBoolean("fast_monitor",
                                                true),
                                        st.optBoolean("screen_off_stop",
                                                true),
                                        st.optBoolean("cache_guide",
                                                true),
                                        st.optBoolean(
                                                "monitor_only_when_off",
                                                true),
                                        st.optBoolean(
                                                "muse_net_manual_off",
                                                false));
                                Toast.makeText(MainActivity.this,
                                        "已恢复到修改前设置,正在重检",
                                        Toast.LENGTH_LONG).show();
                                runSelfCheck();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 一键设置入口:先存修改前快照;无出口结果先检测再设置。 */
    private void runOneClickSetup() {
        saveSnapshot("一键设置前");
        setupDone.clear();
        setupDone.add("已保存修改前备份(可一键恢复)");
        if (lastResult == null
                || lastResult.countryCode.length() == 0) {
            pendingSetup = true;
            selfCheckSummary.setText("一键设置:先检测出口国家…");
            if (!checking) startCheck();
            return;
        }
        applyOneClickSetup(lastResult);
    }

    private void applyOneClickSetup(RegionChecker.Result r) {
        manualQueue.clear();
        // 1) 锁定当前出口国家
        if (r.countryCode.length() > 0) {
            RegionChecker.setLock(this,
                    r.countryCode.toUpperCase(Locale.US), r.country);
            setupDone.add("锁定出口国家:" + r.country + "("
                    + r.countryCode + ")");
        } else {
            setupDone.add("出口国家未检测到,未锁定(手动处理)");
            manualQueue.add(ACT_LOCK);
        }
        if (r.asn.length() > 0) {
            RegionChecker.setLockAsns(this, r.asn);
            setupDone.add("锁定常用 ASN:" + r.asn + "(偏离拦截)");
        } else {
            setupDone.add("出口 ASN 未检测到,未锁定 ASN");
        }
        // 2) 常驻服务 + 兜底链 + 心跳
        try {
            startForegroundService(
                    new Intent(this, RegionCheckService.class));
            setupDone.add("开启常驻服务");
        } catch (Exception e) {
            setupDone.add("常驻服务拉起失败:"
                    + e.getClass().getSimpleName());
        }
        KeepAlive.setServiceEnabled(this, true);
        KeepAlive.scheduleAll(this);
        KeepAlive.heartbeat(this, "setup");
        setupDone.add("补排 JobScheduler/闹钟兜底链");
        // 3) 目标应用默认包含 Muse(按应用名/包名找,不编造包名)
        Set<String> targets = RegionChecker.getTargets(this);
        String musePkg = findMusePackage();
        if (musePkg.length() > 0) {
            if (targets.add(musePkg)) {
                RegionChecker.setTargets(this, targets);
                setupDone.add("拦截目标加入 Muse(" + musePkg + ")");
            } else {
                setupDone.add("拦截目标已包含 Muse");
            }
        } else {
            setupDone.add("未找到 Muse 应用,目标未自动添加");
            manualQueue.add(ACT_TARGETS);
        }
        // 4) 严格模式按推荐:关(环境警告只提示,避免永远非绿)
        RegionChecker.setStrictMode(this, false);
        setupDone.add("严格模式:关(推荐,环境警告只提示不拦截)");
        // 4b) v9 状态异常强停目标:开(jj 要求,默认开)
        TargetStopper.setEnabled(this, true);
        setupDone.add("状态异常强停目标应用:开(红/黄自动停止)");
        // 4c) v12 打开前实时复检 + 前台加密监测:开(默认)
        RegionChecker.setOpenRecheck(this, true);
        setupDone.add("打开前实时检查:开(绿灯才打开)");
        RegionChecker.setFastMonitor(this, true);
        RegionCheckService.refreshFastMode();
        setupDone.add("前台加密监测:开(Muse 前台每30秒检测)");
        // 4d) v13 息屏自动关闭 Muse:开(默认)
        RegionChecker.setScreenOffStop(this, true);
        setupDone.add("息屏自动关闭 Muse:开(息屏即强停)");
        // 4e) v14 异常时提醒清理缓存:开(默认,仅引导)
        CacheGuide.setEnabled(this, true);
        setupDone.add("异常时提醒清理缓存:开(红/黄引导手动清)");
        NetAccess.setEnabled(this, true);
        setupDone.add("联网全关时仅监测:开(手动标记全关后只记录"
                + "不提醒;标记保持现状)");
        refreshLockText();
        refreshTargetText();
        refreshStrictButton(); refreshAsnLockButton();
        refreshVpnButton();
        refreshTravelButton();
        refreshSoftStaleButton();
        refreshForceStopButton();
        refreshOpenRecheckButton();
        refreshFastMonitorButton();
        refreshScreenOffButton();
        refreshCacheGuideButton();
        refreshMonitorOnlyButtons();
        refreshOpenMode();
        refreshServiceButton();
        refreshKeepAlive();
        // 5) 系统级项目:无法程序代开,排队引导;未开完清单保持未完成
        if (!accessibilityEnabled()) manualQueue.add(ACT_ACCESSIBILITY);
        if (!notificationsEnabled()) manualQueue.add(ACT_NOTIFICATION);
        if (!Notifications.disabledChannels(this).isEmpty()) {
            manualQueue.add(ACT_NOTIF_CHANNEL);
        }
        if (!batteryWhitelisted()) manualQueue.add(ACT_BATTERY);
        manualQueue.add(ACT_AUTOSTART);
        manualQueue.add(ACT_POWER);
        manualQueue.add(ACT_HYPEROS_LOCK);
        manualQueue.add(ACT_HYPEROS_POPUP);
        manualQueue.add(ACT_BROWSERS);
        // 6) 立即重检 + 自检清单 + 报告
        setupDone.add("立即重检区域");
        StringBuilder sb = new StringBuilder("已自动设置:\n");
        for (String d : setupDone) sb.append("✅ ").append(d).append("\n");
        sb.append("\n还需手动开启 ").append(manualQueue.size())
                .append(" 项(系统不允许程序代开):\n");
        for (int a : manualQueue) {
            sb.append("⬜ ").append(manualLabel(a)).append("\n");
        }
        sb.append("\n改错了可点「↩ 一键恢复」回到修改前。");
        new AlertDialog.Builder(this)
                .setTitle("一键设置完成(程序内项目)")
                .setMessage(sb.toString().trim())
                .setPositiveButton("逐项去开启",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                guideNextManual();
                            }
                        })
                .setNegativeButton("稍后", null)
                .show();
        runSelfCheck();
    }

    /** 在可启动应用里找 Muse(标签或包名含 muse)。 */
    private String findMusePackage() {
        try {
            Intent query = new Intent(Intent.ACTION_MAIN);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo info : getPackageManager()
                    .queryIntentActivities(query, 0)) {
                String pkg = info.activityInfo.packageName;
                if (pkg.equals(getPackageName())) continue;
                String label = String.valueOf(
                        info.loadLabel(getPackageManager()));
                if (label.equalsIgnoreCase("Muse")
                        || pkg.toLowerCase(Locale.US).contains("muse")) {
                    return pkg;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }
}
