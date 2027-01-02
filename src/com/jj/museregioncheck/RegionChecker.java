package com.jj.museregioncheck;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.ProxyInfo;
import android.os.Build;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 共享检测逻辑 v4:多信号、fail-closed。
v4 新增:常用国家锁定(偏离→红)、1 小时国家跳变检测(→黄,连续两次一致恢复)、
IP 类型/ASN(数据中心/代理提示)、时区/SIM/DNS 环境一致性自检。
数据中心 IP、时区、SIM 不一致默认只警告不拦截(出口节点多为托管 IP、
SIM 国家与出口国家常不同,强制拦截会使应用永远非绿),严格模式开启后才拦截。
 * 绿色必须同时满足:网络已验证(非 captive portal)、双源出口国家一致
 * (任一源失败可用另一源)、IPv4/IPv6 出口国家一致(无 v6 不算异常)、
 * muse.ai 可达且最终 URL 与正文均无区域拦截字样。
 * 任一关键信号异常 → 黄色(拦截);检测到拦截字样 → 红色(拦截)。
 * 状态超过 10 分钟未更新视为过期,按黄色拦截。
 * v7(Grok 联网搜索建议采纳):VPN 隧道状态(TRANSPORT_VPN,可设
 * 「要求本检测应用走 VPN」,默认网络未走隧道时拦截;默认只提示)、
 * muse.ai 多域名出口核对(重定向链主机 + Cloudflare cf-ray colo
 * 国家 + 解析 IP 国家粗检)、系统语言一致性、ASN/IP 类型突变告警
 * (与跳变联动加权)、系统代理检测。
 * 只做检测提醒,无代理/伪装/绕过功能。
 */
public final class RegionChecker {

    public static final int STATE_YELLOW = 0;
    public static final int STATE_GREEN = 1;
    public static final int STATE_RED = 2;

    public static final String PREFS = "region_check";
    public static final String KEY_STATE = "state";
    public static final String KEY_STATE_TEXT = "state_text";
    public static final String KEY_TARGET_PKG = "target_pkg";       // v2 单目标,迁移用
    public static final String KEY_TARGET_LABEL = "target_label";   // v2
    public static final String KEY_TARGETS = "target_pkgs";         // v3 多目标 Set
    public static final String KEY_SERVICE_ENABLED = "service_enabled";
    public static final String KEY_LAST_CHECK = "last_check_ms";
    public static final String KEY_HAS_STATE = "has_state";
    public static final String KEY_COUNTRY = "country";
    public static final String KEY_HISTORY = "history";
    public static final String KEY_LOCK_CODE = "lock_country_code";
    public static final String KEY_LOCK_NAME = "lock_country_name";
    public static final String KEY_STRICT = "strict_mode";
    public static final String KEY_ASN = "asn";
    public static final String KEY_JUMP_HOLD = "jump_hold";
    public static final String KEY_STABLE_CODE = "stable_code";
    public static final String KEY_STABLE_COUNT = "stable_count";
    public static final String KEY_STABLE_MS = "stable_ms";
    public static final String KEY_LOCK_DEV = "lock_deviation";
    // v7
    public static final String KEY_REQUIRE_VPN = "require_vpn";
    public static final String KEY_OPEN_CHROME_FIRST = "open_chrome_first";
    // v11 手动指定的 Muse 应用包名
    public static final String KEY_MUSE_PKG = "muse_pkg";
    public static final String KEY_VPN_BASELINE = "vpn_baseline_seen";
    public static final String KEY_VPN_DOWN = "vpn_down";
    public static final String KEY_CONN_TYPE = "conn_type";
    // v8
    public static final String KEY_TRAVEL_UNTIL = "travel_until_ms";
    public static final String KEY_SOFT_STALE = "soft_stale";
    public static final String KEY_BLOCK_LOG = "block_log";
    public static final String KEY_COUNTRY_CODE = "country_code";
    public static final String KEY_SOFT_RELEASE_NOTIFIED = "soft_release_notified_for";
    // v9 状态异常自动停止目标应用(默认开)
    public static final String KEY_FORCE_STOP_TARGETS = "force_stop_targets";
    public static final String KEY_FORCE_STOP_DONE = "force_stop_done";
    // v12 打开前实时复检 / 目标前台加密监测(均默认开)
    public static final String KEY_OPEN_RECHECK = "open_recheck";
    public static final String KEY_FAST_MONITOR = "fast_monitor";
    // v13 息屏自动关闭 Muse(默认开);handled=本次息屏已执行,
    // 亮屏后清除,兜底补查据此避免同一次息屏重复记日志
    public static final String KEY_SCREEN_OFF_STOP = "screen_off_stop";
    public static final String KEY_SCREEN_OFF_HANDLED =
            "screen_off_handled";
    public static final String KEY_SCREEN_OFF_LAST_MS =
            "screen_off_last_ms";
    // v14 异常时提醒清理 Muse 缓存(默认开,仅引导不自动清);
    // done/dialog_done=本轮异常已提醒/已弹窗,转绿重置
    public static final String KEY_CACHE_GUIDE = "cache_guide";
    public static final String KEY_CACHE_GUIDE_DONE =
            "cache_guide_done";
    public static final String KEY_CACHE_GUIDE_DIALOG_DONE =
            "cache_guide_dialog_done";
    // v15 Muse 联网全关时不提醒(默认开)+ 手动标记联网全关;
    // v24 起只抑制提醒,拦截/强停照常(键名不变,兼容旧备份)
    // (无公开 API 可读其他应用联网开关,只能手动标记,见 NetAccess)
    public static final String KEY_MONITOR_ONLY_WHEN_OFF =
            "monitor_only_when_off";
    // v18 三源共识 / RIPE ASN 核验 / 常用 ASN 锁定
    public static final String KEY_LOCK_ASNS = "lock_asns";
    public static final String KEY_ASN_LOCK_DEV = "asn_lock_deviation";
    public static final String KEY_RIPE_CACHE_IP = "ripe_cache_ip";
    public static final String KEY_RIPE_CACHE_ASNS = "ripe_cache_asns";
    public static final String KEY_RIPE_CACHE_PREFIX = "ripe_cache_prefix";
    public static final String KEY_RIPE_CACHE_MS = "ripe_cache_ms";
    public static final String KEY_MUSE_NET_MANUAL_OFF =
            "muse_net_manual_off";
    // v23 IPv6 前缀级一致性(临时地址轮换只比 /64 前缀)
    public static final String KEY_IPV6_ADDR = "ipv6_addr";
    public static final String KEY_IPV6_PREFIX = "ipv6_prefix";
    public static final long SOFT_STALE_RELEASE_MS = 30L * 60L * 1000L;

    public static final long FRESH_MS = 10L * 60L * 1000L;
    private static final int HISTORY_MAX = 400; // 24h 跳变统计

    private static final String[] BLOCK_PHRASES = {
            "unsupported region",
            "unsupported-region",
            "not available in your country",
            "not available in your region",
            "not-available-in-your-country",
            "not supported in your country",
            "not supported in your region",
            "geo restricted",
            "geo-restricted",
            "region not supported",
            "不支持的区域",
            "不支持区域",
            "所在地区不支持",
            "所在区域不支持"
    };

    private RegionChecker() {}

    public static class Result {
        public String ip = "", country = "", countryCode = "", city = "", org = "";
        public String countryA = "", countryCodeA = "";   // ipapi.co
        public String countryB = "", countryCodeB = "";   // ipwho.is
        public String countryCodeC = "", ipC = "", coloC = ""; // Cloudflare trace
        public int sourceCount = 0;
        public boolean sourcesDisagree = false;
        public boolean cityDisagree = false;
        public boolean asnMismatch = false;
        public boolean ripeOk = false;
        public String ripeAsns = "", ripePrefix = "";
        public String lockAsns = "";
        public boolean asnLockDeviation = false;
        public boolean prevAsnLockDev = false;
        public boolean torSuspect = false;
        // v19 离线情报(OpenASN 分类 + Tor 官方名单)
        public int offlineCode = -1;
        public String offlineCategory = "";
        public boolean offlineRisky = false;
        public boolean offlineUnknown = false;
        public boolean riskBlock = false;
        public boolean torListHit = false;
        public boolean intelMissing = false;
        public String ipv4 = "", ipv6 = "", ipv6Country = "";
        public int museStatus = -1;
        public String museFinalUrl = "";
        public boolean ipOk = false;
        public boolean blocked = false;
        public boolean networkValidated = false;
        public boolean hasNetwork = false;
        // v21 captive portal / Private DNS(辅助信号)
        public boolean captivePortal = false;
        public boolean privateDnsActive = false;
        public String privateDnsServer = "";
        // v4
        public String asn = "", connType = "", ipTimezone = "";
        public String lockCode = "", lockName = "";
        public boolean lockDeviation = false;
        public boolean jumpHold = false, jumpNew = false;
        public int jumps24h = 0;
        public boolean hostingSuspect = false;
        public String simCountry = "", deviceTimezone = "";
        public boolean tzMismatch = false, simMismatch = false;
        public boolean dnsOk = false, dnsChecked = false;
        // v23 出口一致性增量(辅助信号,正向证据才收紧)
        public String dnsServers = "", dnsServerCountry = "";
        public String dnsServerAsn = "";
        public boolean dnsMismatch = false; // 解析器在另一支持国家
        public boolean dnsBlock = false;    // 解析器在不支持地区
        public boolean cgnatLocal = false;  // 本地地址在 CGNAT 段
        public boolean exitNonPublic = false; // 出口本身非公网地址
        public boolean homeRouting = false; // 漫游疑似回母网出口
        public String udpIp = "", udpCountry = "";
        public boolean udpChecked = false, udpOk = false;
        public boolean udpMismatch = false; // UDP 出口国家不一致
        public String ipv6Prefix = "";
        public boolean strictMode = false;
        public String prevAsn = "";
        public boolean prevLockDev = false;
        // v7 VPN 隧道
        public boolean vpnTransport = false;
        public boolean requireVpn = false;
        public boolean vpnDown = false;        // 要求 VPN 但未走 VPN
        public boolean vpnBaselineSeen = false;
        public boolean prevVpnDown = false;
        // v7 多域名核对
        public String museColo = "";           // cf-ray 机房代码,如 NRT
        public String museColoCountry = "";    // 机房所在国家代码(粗)
        public boolean domainBlock = false;    // colo 在不支持地区
        public String museResolvedIp = "";
        public String museResolvedCountry = "";
        // v7 语言 / 系统代理 / ASN 突变
        public String localeTag = "";
        public boolean localeMismatch = false;
        public String systemProxy = "";
        public boolean asnTypeMutation = false;
        public String prevConnType = "";
        public boolean mutationBlock = false;  // 突变+跳变联动拦截
        // v8 漫游/差旅/跳变豁免
        public int roaming = -1; // -1 未知 0 否 1 是
        public String simMcc = "", networkMcc = "", networkOperator = "";
        public boolean travelMode = false;
        public boolean lockDeviationTravel = false;
        public boolean jumpExempt = false;
        public String jumpExemptReason = "";
        public final List<String> notes = new ArrayList<String>();
        public int state = STATE_YELLOW;
        public long checkedAt = 0;

        public String stateText() {
            if (travelMode && state == STATE_GREEN)
                return "🟢 差旅模式中，当前出口未见区域拦截，可以打开 Muse 登录";
            if (torListHit) return "🟡 出口 IP 在 Tor 官方出口名单中，已阻止打开 Muse";
            if (riskBlock) return "🟡 出口为" + offlineCategory
                    + "网络且未锁定该 ASN，已阻止打开 Muse";
            if (asnLockDeviation) return "🟡 出口 ASN 已偏离锁定 ASN "
                    + lockAsns + "→" + asn + "，已阻止打开 Muse";
            if (sourcesDisagree) return "🟡 多源出口国家不一致，已阻止打开 Muse";
            if (dnsBlock) return "🟡 DNS 解析器位于不支持地区，已阻止打开 Muse";
            if (udpMismatch) return "🟡 UDP 出口国家与 TCP 出口不一致，已阻止打开 Muse";
            if (exitNonPublic) return "🟡 出口地址非公网地址，无法确认区域，已阻止打开 Muse";
            if (lockDeviation) return "🔴 出口国家已偏离锁定国家 "
                    + lockCode + "→" + countryCode + "，已阻止打开 Muse";
            if (state == STATE_RED) return "🔴 当前在不支持区域，已阻止打开 Muse";
            if (vpnDown) return "🟡 本检测应用未走 VPN（已要求），已阻止打开 Muse";
            if (jumpHold) return "🟡 出口国家频繁跳变，已阻止打开 Muse";
            if (state == STATE_GREEN) return "🟢 当前出口未见区域拦截，可以打开 Muse 登录";
            return "🟡 无法确认区域安全，先别登录";
        }

        public String notesText() {
            StringBuilder sb = new StringBuilder();
            for (String n : notes) {
                if (sb.length() > 0) sb.append("；");
                sb.append(n);
            }
            return sb.toString();
        }

        public String residentText() {
            String time = new SimpleDateFormat("HH:mm", Locale.CHINA)
                    .format(new Date(checkedAt > 0 ? checkedAt
                            : System.currentTimeMillis()));
            String c = country.length() > 0 ? country : "未知地区";
            return stateText() + "\n" + c + " · 上次检测 " + time;
        }
    }

    public interface Callback {
        void onResult(Result r, int oldState);
    }

    // ---- 异步检测:全局单飞,多调用方合并回调 ----
    private static boolean asyncRunning = false;
    private static final List<Callback> pendingCallbacks =
            new ArrayList<Callback>();
    private static long lastAsyncStartMs = 0;

    private static final List<Callback> freshCallbacks =
            new ArrayList<Callback>();
    private static final String TAG = "RegionChecker";
    private static final long CHECK_DEADLINE_MS = 16000L;
    /** v20 打开前复检 UI 超时 = 底层 deadline + 2 秒,消除错位误拦。 */
    public static final long OPEN_RECHECK_TIMEOUT_MS =
            CHECK_DEADLINE_MS + 2000L;
    /** v20 前台加密:全量三源间隔;30 秒只做轻量探测。 */
    public static final long FULL_CHECK_INTERVAL_MS = 5L * 60L * 1000L;
    private static final long LIGHT_PROBE_DEADLINE_MS = 9000L;

    /** v20 共享线程池:检测工作线程+并行信号+轻量探测统一收敛。 */
    private static final ExecutorService CHECK_POOL =
            Executors.newFixedThreadPool(12, new ThreadFactory() {
                private int seq = 0;
                @Override public synchronized Thread newThread(
                        Runnable r) {
                    Thread t = new Thread(r,
                            "RegionCheck-" + (++seq));
                    t.setDaemon(true);
                    return t;
                }
            });

    /** v20 一次检测的在途连接登记,超时统一 disconnect。 */
    static final class ConnBag {
        private final Set<HttpURLConnection> conns =
                java.util.Collections.synchronizedSet(
                        new HashSet<HttpURLConnection>());
        void add(HttpURLConnection c) { conns.add(c); }
        void remove(HttpURLConnection c) { conns.remove(c); }
        void disconnectAll() {
            synchronized (conns) {
                for (HttpURLConnection c
                        : new ArrayList<HttpURLConnection>(conns)) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
                conns.clear();
            }
        }
    }

    // v20 轻量探测基线:最近一次全量检测的出口(进程内,重启后
    // 基线为空→先全量,不凭旧结论轻量放行)
    private static volatile long lastFullCheckMs = 0;
    private static volatile String baselineIp = "";
    private static volatile String baselineCode = "";
    private static boolean lightRunning = false;
    private static final long MAX_NETWORK_BACKOFF_MS = 120000L;
    private static volatile String appVersion = "unknown";
    private static int networkFailureCount = 0;
    private static long networkBackoffUntilMs = 0;
    // v21 情报源 429 熔断:host -> 冷却截止(elapsedRealtime)
    private static final java.util.Map<String, Long> hostCooldownUntilMs =
            new java.util.HashMap<String, Long>();

    public static void clearNetworkBackoff() {
        synchronized (RegionChecker.class) {
            networkFailureCount = 0;
            networkBackoffUntilMs = 0;
        }
    }

    private static String userAgent() {
        return "Mozilla/5.0 (Linux; Android) MuseRegionCheck/"
                + appVersion;
    }

    private static String validCountryCode(String code) {
        if (code == null) return "";
        String c = code.trim().toUpperCase(Locale.US);
        return c.matches("[A-Z]{2}") ? c : "";
    }

    public static String normalizeAsn(String asn) {
        if (asn == null) return "";
        String a = asn.trim().toUpperCase(Locale.US);
        if (a.startsWith("AS")) a = a.substring(2);
        return a.matches("[0-9]+") ? "AS" + a : "";
    }

    public static String lockAsns(Context ctx) {
        return prefs(ctx).getString(KEY_LOCK_ASNS, "");
    }

    public static void setLockAsns(Context ctx, String asns) {
        java.util.LinkedHashSet<String> out =
                new java.util.LinkedHashSet<String>();
        if (asns != null) {
            for (String a : asns.split("[,\\s]+")) {
                String n = normalizeAsn(a);
                if (n.length() > 0) out.add(n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String a : out) {
            if (sb.length() > 0) sb.append(",");
            sb.append(a);
        }
        prefs(ctx).edit().putString(KEY_LOCK_ASNS, sb.toString()).apply();
    }

    public static boolean isChecking() {
        synchronized (RegionChecker.class) {
            return asyncRunning;
        }
    }

    /**
     * 异步检测并保存/发过渡通知,回调在主线程。
     * force=false 时距上次检测开始不足 10 秒则跳过(防抖),返回 false。
     */
    public static boolean asyncCheck(final Context ctx, boolean force,
                                     Callback callback) {
        final Context app = ctx.getApplicationContext();
        synchronized (RegionChecker.class) {
            long now = System.currentTimeMillis();
            if (asyncRunning) {
                if (callback != null) pendingCallbacks.add(callback);
                return true;
            }
            if (!force && (now - lastAsyncStartMs < 10000
                    || SystemClock.elapsedRealtime()
                    < networkBackoffUntilMs)) {
                return false;
            }
            asyncRunning = true;
            lastAsyncStartMs = now;
            if (callback != null) pendingCallbacks.add(callback);
        }
        startAsync(app);
        return true;
    }

    /**
     * v12 打开前实时复检:保证回调拿到的是调用之后才开始的
     * 全新检测结论,不用缓存、也不搭正在跑的旧检测的车——
     * 若已有检测在跑,等它结束后立刻再跑一次新的。
     */
    public static void asyncFreshCheck(final Context ctx,
                                       Callback callback) {
        final Context app = ctx.getApplicationContext();
        synchronized (RegionChecker.class) {
            if (asyncRunning) {
                if (callback != null) freshCallbacks.add(callback);
                return;
            }
            asyncRunning = true;
            lastAsyncStartMs = System.currentTimeMillis();
            if (callback != null) pendingCallbacks.add(callback);
        }
        startAsync(app);
    }

    private static void startAsync(final Context app) {
        try {
            CHECK_POOL.execute(new Runnable() {
                @Override public void run() {
                    runAsyncLoop(app);
                }
            });
        } catch (Throwable error) {
            handleAsyncFatal(app, error);
        }
    }

    /**
     * v20 前台加密监测 tick:绿灯且全量结论未满 5 分钟时只做
     * 轻量探测(Cloudflare trace + muse.ai,不打 ipapi/ipwho,
     * 避免 30 秒轮询触发限流→反复黄灯);轻量发现异常(出口
     * IP/国家变化、muse.ai 拦截/不可达、网络未验证、VPN
     * 要求未满足、Tor 名单命中)立即强制全量复检,全量结论
     * 非绿照常强停——fail-closed 不削弱。非绿/基线缺失/
     * 全量到期直接全量。轻量正常不刷新全量时间戳,绿灯
     * 新鲜度仍由 5 分钟全量维持。
     */
    public static boolean asyncFastTick(final Context ctx,
                                        Callback callback) {
        final Context app = ctx.getApplicationContext();
        synchronized (RegionChecker.class) {
            if (asyncRunning || lightRunning) return false;
            long now = System.currentTimeMillis();
            boolean fullDue = lastFullCheckMs == 0
                    || now - lastFullCheckMs >= FULL_CHECK_INTERVAL_MS
                    || baselineCode.length() == 0
                    || prefs(app).getInt(KEY_STATE, STATE_YELLOW)
                            != STATE_GREEN;
            if (fullDue) {
                // 全量走原路径(10 秒防抖+失败退避在 asyncCheck 内)
                return asyncCheck(app, false, callback);
            }
            lightRunning = true;
        }
        try {
            CHECK_POOL.execute(new Runnable() {
                @Override public void run() {
                    lightProbe(app, callback);
                }
            });
        } catch (Throwable error) {
            synchronized (RegionChecker.class) {
                lightRunning = false;
            }
            Log.e(TAG, "light probe submit failed", error);
            return asyncCheck(app, true, callback);
        }
        return true;
    }

    private static void lightProbe(final Context app,
                                   final Callback callback) {
        boolean anomaly = false;
        final ConnBag bag = new ConnBag();
        try {
            // 网络层先查:未验证/VPN 要求未满足直接异常
            ConnectivityManager cm = (ConnectivityManager)
                    app.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm != null ? cm.getActiveNetwork() : null;
            NetworkCapabilities caps = net != null
                    ? cm.getNetworkCapabilities(net) : null;
            boolean validated = caps != null
                    && caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            boolean vpn = caps != null && caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN);
            if (!validated) anomaly = true;
            if (prefs(app).getBoolean(KEY_REQUIRE_VPN, false)
                    && !vpn) anomaly = true;

            final String[] traceIp = {""}, traceCode = {""};
            final boolean[] traceOk = {false}, museOk = {false};
            Future<?> fTrace = CHECK_POOL.submit(new Runnable() {
                @Override public void run() {
                    try {
                        String body = fetch(
                                "https://www.cloudflare.com"
                                        + "/cdn-cgi/trace",
                                7000, bag).body;
                        for (String line : body.split("\n")) {
                            int eq = line.indexOf('=');
                            if (eq <= 0) continue;
                            String k = line.substring(0, eq).trim();
                            String v = line.substring(eq + 1).trim();
                            if ("ip".equals(k)) traceIp[0] = v;
                            else if ("loc".equals(k)) {
                                traceCode[0] = validCountryCode(v);
                            }
                        }
                        traceOk[0] = traceIp[0].length() > 0
                                && traceCode[0].length() == 2
                                && !"XX".equals(traceCode[0]);
                    } catch (Exception ignored) {
                    }
                }
            });
            Future<?> fMuse = CHECK_POOL.submit(new Runnable() {
                @Override public void run() {
                    try {
                        FetchResult fr = fetchManual(
                                "https://muse.ai/", 8000, bag);
                        if (fr.status < 200 || fr.status >= 400) return;
                        String hay = (fr.finalUrl + "\n" + fr.body)
                                .toLowerCase(Locale.US);
                        for (String phrase : BLOCK_PHRASES) {
                            if (hay.contains(phrase)) return;
                        }
                        String host = new URL(fr.finalUrl).getHost()
                                .toLowerCase(Locale.US);
                        if (!host.equals("muse.ai")
                                && !host.endsWith(".muse.ai")) return;
                        String coloCountry = coloCountry(fr.colo);
                        if (coloCountry.length() > 0
                                && isUnsupportedColo(coloCountry)
                                && !isUnsupportedColo(baselineCode)) {
                            return;
                        }
                        museOk[0] = true;
                    } catch (Exception ignored) {
                    }
                }
            });
            long deadline = SystemClock.elapsedRealtime()
                    + LIGHT_PROBE_DEADLINE_MS;
            for (Future<?> f : new Future<?>[]{fTrace, fMuse}) {
                long remaining = deadline
                        - SystemClock.elapsedRealtime();
                try {
                    if (remaining > 0) {
                        f.get(remaining, TimeUnit.MILLISECONDS);
                    }
                } catch (Exception timeout) {
                    anomaly = true;
                }
                if (!f.isDone()) {
                    f.cancel(true);
                    anomaly = true;
                }
            }
            if (!traceOk[0] || !museOk[0]) anomaly = true;
            if (traceOk[0]) {
                if (!traceCode[0].equals(baselineCode)) anomaly = true;
                // 同族 IP 变化→全量(IP 变化时全量复检);
                // v4/v6 家族不同不比地址,国家已比对
                boolean sameFamily =
                        traceIp[0].contains(":")
                                == baselineIp.contains(":");
                if (sameFamily && baselineIp.length() > 0
                        && !traceIp[0].equals(baselineIp)) {
                    anomaly = true;
                }
                if (OfflineIntel.isTorExit(app, traceIp[0])) {
                    anomaly = true;
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "light probe failed", error);
            anomaly = true;
        } finally {
            bag.disconnectAll();
            synchronized (RegionChecker.class) {
                lightRunning = false;
            }
        }
        if (anomaly) {
            // 异常立即强制全量(fail-closed),结论非绿走强停链
            asyncCheck(app, true, callback);
        }
    }

    /** 异常兜底、状态复位与 fresh 复检统一在一个受控工作线程中。 */
    private static void runAsyncLoop(Context app) {
        try {
            while (true) {
                Result r;
                int oldState = prefs(app).getInt(KEY_STATE, STATE_YELLOW);
                boolean hadState = prefs(app)
                        .getBoolean(KEY_HAS_STATE, false);
                try {
                    r = check(app);
                    oldState = saveResult(app, r);
                    handleTransition(app, oldState, r, hadState);
                    TargetStopper.onCheckResult(app, r);
                    CacheGuide.onCheckResult(app, r);
                    RegionCheckService.onExternalResult(r);
                } catch (Throwable error) {
                    Log.e(TAG, "check pipeline failed", error);
                    r = failureResult("检测内部异常,已按黄灯处理", error);
                    try {
                        oldState = saveResult(app, r);
                        handleTransition(app, oldState, r, hadState);
                        TargetStopper.onCheckResult(app, r);
                        CacheGuide.onCheckResult(app, r);
                        RegionCheckService.onExternalResult(r);
                    } catch (Throwable saveError) {
                        Log.e(TAG, "failed to persist fallback result",
                                saveError);
                    }
                }
                recordNetworkOutcome(r);
                final List<Callback> callbacks;
                final boolean rerun;
                synchronized (RegionChecker.class) {
                    callbacks = new ArrayList<Callback>(pendingCallbacks);
                    pendingCallbacks.clear();
                    if (!freshCallbacks.isEmpty()) {
                        pendingCallbacks.addAll(freshCallbacks);
                        freshCallbacks.clear();
                        lastAsyncStartMs = System.currentTimeMillis();
                        rerun = true;
                    } else {
                        asyncRunning = false;
                        rerun = false;
                    }
                }
                postCallbacks(callbacks, r, oldState);
                if (!rerun) return;
            }
        } catch (Throwable fatal) {
            handleAsyncFatal(app, fatal);
        }
    }

    private static void handleAsyncFatal(Context app, Throwable fatal) {
        Log.e(TAG, "async worker failed", fatal);
        final List<Callback> callbacks = new ArrayList<Callback>();
        synchronized (RegionChecker.class) {
            asyncRunning = false;
            callbacks.addAll(pendingCallbacks);
            pendingCallbacks.clear();
            callbacks.addAll(freshCallbacks);
            freshCallbacks.clear();
        }
        Result fallback = failureResult("检测未能完成,请重新检测", fatal);
        int oldState = STATE_YELLOW;
        try {
            oldState = saveResult(app, fallback);
            TargetStopper.onCheckResult(app, fallback);
            CacheGuide.onCheckResult(app, fallback);
            RegionCheckService.onExternalResult(fallback);
        } catch (Throwable ignored) {
        }
        postCallbacks(callbacks, fallback, oldState);
    }

    private static Result failureResult(String message, Throwable error) {
        Result r = new Result();
        r.checkedAt = System.currentTimeMillis();
        r.state = STATE_YELLOW;
        r.notes.add(message + "("
                + error.getClass().getSimpleName() + ")");
        return r;
    }

    private static void postCallbacks(final List<Callback> callbacks,
                                      final Result result,
                                      final int oldState) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                for (Callback cb : callbacks) {
                    try {
                        cb.onResult(result, oldState);
                    } catch (Throwable callbackError) {
                        Log.e(TAG, "callback failed", callbackError);
                    }
                }
            }
        });
    }

    /** 网络失败后台退避 30/60/120 秒封顶;手动复检/网络恢复可强制发起。 */
    private static void recordNetworkOutcome(Result r) {
        synchronized (RegionChecker.class) {
            boolean networkFailed = !r.hasNetwork || !r.networkValidated
                    || !r.ipOk || r.museStatus < 0;
            if (networkFailed) {
                networkFailureCount = Math.min(3, networkFailureCount + 1);
                long base = Math.min(MAX_NETWORK_BACKOFF_MS,
                        30000L * (1L << (networkFailureCount - 1)));
                // v21 jitter ±20%,避免多源/多轮同步重试撞限流
                long delay = base + (long) (base * 0.2
                        * (Math.random() * 2 - 1));
                networkBackoffUntilMs = SystemClock.elapsedRealtime()
                        + delay;
            } else {
                networkFailureCount = 0;
                networkBackoffUntilMs = 0;
            }
        }
    }

    /** 状态过渡通知:变红高优先级;红/黄恢复绿普通通知。 */
    private static void handleTransition(Context ctx, int oldState, Result r,
                                         boolean hadState) {
        if (!hadState) return;
        // v24 不提醒模式(Muse 联网全关):只抑制状态过渡提醒通知;
        // 拦截/强停由无障碍与 TargetStopper 照常执行,不查此状态
        if (NetAccess.monitorOnly(ctx)) return;
        if (r.lockDeviation && !r.prevLockDev) {
            Notifications.alert(ctx,
                    "出口国家已偏离锁定国家 " + r.lockCode + "→"
                            + r.countryCode + "，已阻止打开",
                    "出口国家跳变是登录异常的常见触发。切回锁定国家的"
                            + "固定出口后重新检测，变绿再打开 Muse。");
        } else if (r.asnLockDeviation && !r.prevAsnLockDev) {
            Notifications.alert(ctx,
                    "出口 ASN 已偏离锁定 ASN，已阻止打开 Muse",
                    "锁定 " + r.lockAsns + "，当前 " + r.asn
                            + "（" + r.org + "）。出口网络已变化，"
                            + "切回常用出口或确认后重新锁定 ASN。");
        } else if (r.jumpNew) {
            Notifications.alert(ctx, "出口国家频繁跳变，已阻止打开 Muse",
                    "1 小时内出现多个出口国家。固定一个国家出口，"
                            + "连续两次检测一致后自动恢复。");
        } else if (r.state == STATE_RED && oldState != STATE_RED) {
            Notifications.alert(ctx,
                    "当前在不支持区域，已阻止打开 Muse",
                    "检测到区域拦截提示。换到合规网络后重新检测，变绿再打开 Muse 登录。");
        } else if (r.state == STATE_GREEN && oldState != STATE_GREEN) {
            Notifications.info(ctx,
                    "区域已恢复正常，可以打开 Muse",
                    (r.country.length() > 0 ? r.country + " · " : "")
                            + "当前出口未见区域拦截。");
        }
        if (r.vpnDown && !r.prevVpnDown) {
            Notifications.alert(ctx, "本检测应用未走 VPN，已阻止打开 Muse",
                    "本检测应用的默认网络未走 VPN 隧道（已开启对应要求）。"
                            + "这不代表也无法证明 Muse 应用的实际路由；"
                            + "恢复本应用隧道并重新检测变绿后再打开 Muse。");
        } else if (!r.vpnDown && r.prevVpnDown && r.vpnTransport) {
            Notifications.info(ctx, "本检测应用 VPN 已恢复",
                    "本检测应用默认网络已重新走 VPN，正在按出口区域结论放行。");
        }
        if (r.jumpExempt) {
            Notifications.info(ctx, "出口国家变化（已豁免拦截）",
                    r.jumpExemptReason + "。同 ASN/运营商网关跳变只通知"
                            + "不拦截，已记录日志。");
        }
        if (r.asnTypeMutation) {
            Notifications.alert(ctx, "出口 IP 类型突变",
                    "IP 类型 " + r.prevConnType + " → " + r.connType
                            + "（" + r.asn + " " + r.org + "）。"
                            + "住宅/IDC 类型突变是登录异常信号，"
                            + "建议固定出口后重新检测。");
        }
        if (r.asn.length() > 0 && r.prevAsn.length() > 0
                && !r.asn.equals(r.prevAsn)) {
            Notifications.info(ctx, "出口 ASN 已变化",
                    r.prevAsn + " → " + r.asn
                            + "（" + r.org + "）。出口频繁变化会增加"
                            + "登录异常风险，建议固定出口。");
        }
    }

    /** 同步检测,须在后台线程调用。各信号并行抓取。 */
    public static Result check(Context ctx) {
        try {
            String v = ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0).versionName;
            if (v != null) appVersion = v;
        } catch (Exception ignored) {
        }
        final Result r = new Result();
        r.checkedAt = System.currentTimeMillis();
        final ConnBag bag = new ConnBag();

        // 信号 0:网络连通性 / captive portal
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm != null ? cm.getActiveNetwork() : null;
            if (net != null) {
                r.hasNetwork = true;
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                r.networkValidated = caps != null
                        && caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                r.vpnTransport = caps != null && caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN);
                r.captivePortal = caps != null && caps.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                LinkProperties lp = cm.getLinkProperties(net);
                if (lp != null) {
                    if (Build.VERSION.SDK_INT >= 28) {
                        r.privateDnsActive = lp.isPrivateDnsActive();
                        String pd = lp.getPrivateDnsServerName();
                        r.privateDnsServer = pd != null ? pd : "";
                    }
                    // v23:系统 DNS 服务器列表(LinkProperties 公开 API)
                    StringBuilder dsb = new StringBuilder();
                    for (InetAddress dns : lp.getDnsServers()) {
                        String h = dns.getHostAddress();
                        if (h == null || h.length() == 0) continue;
                        if (dsb.length() > 0) dsb.append(",");
                        dsb.append(h);
                    }
                    r.dnsServers = dsb.toString();
                    // v23:本地地址 CGNAT(100.64/10)识别,仅解释信号
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress a = la.getAddress();
                        if (a != null && isCgnat(a.getHostAddress())) {
                            r.cgnatLocal = true;
                        }
                    }
                }
            }
            // 只认当前应用默认网络的 TRANSPORT_VPN。其他 Network 上
            // 存在 VPN 接口,不代表本应用或 Muse 应用实际经过该隧道。
            // 系统级代理(v7):getDefaultProxy + JVM 代理属性
            if (cm != null) {
                ProxyInfo pi = cm.getDefaultProxy();
                if (pi != null && pi.getHost() != null
                        && pi.getHost().length() > 0) {
                    r.systemProxy = pi.getHost() + ":" + pi.getPort();
                }
            }
            if (r.systemProxy.length() == 0) {
                String ph = System.getProperty("https.proxyHost");
                if (ph == null || ph.length() == 0) {
                    ph = System.getProperty("http.proxyHost");
                }
                if (ph != null && ph.length() > 0) {
                    String pp = System.getProperty("https.proxyPort");
                    if (pp == null) pp = System.getProperty("http.proxyPort");
                    r.systemProxy = ph + (pp != null ? ":" + pp : "");
                }
            }
        } catch (Exception ignored) {
        }
        if (!r.hasNetwork) {
            r.notes.add("无可用网络");
        } else if (r.captivePortal) {
            r.notes.add("网络处于登录门户(captive portal),未探测出口");
        } else if (!r.networkValidated) {
            r.notes.add("网络未通过连通性验证(可能需登录门户),未探测出口");
        }
        if (r.privateDnsActive) {
            r.notes.add("Private DNS 已启用"
                    + (r.privateDnsServer.length() > 0
                            ? "(" + r.privateDnsServer + ")" : "")
                    + ",仅辅助信号");
        }
        // v21 fail-closed 防抖:无网络/门户/未验证时不发探测请求。
        // 此前照常探测可能探到门户 IP,污染国家跳变历史与基线,
        // 结论本来就是黄灯;现在直接黄灯返回,等 VALIDATED
        // 变化回调触发复检。绝不冻结旧绿灯。
        if (!r.hasNetwork || !r.networkValidated || r.captivePortal) {
            r.state = STATE_YELLOW;
            r.travelMode = travelMode(ctx);
            r.strictMode = prefs(ctx).getBoolean(KEY_STRICT, false);
            return r;
        }

        final String[] errA = {""}, errB = {""};
        final boolean[] okA = {false}, okB = {false};
        final String[] ipA = {""}, ipB = {""};
        final String[] cityA = {""}, cityB = {""}, orgA = {""}, orgB = {""};
        final String[] asnA = {""}, asnB = {""}, typeB = {""}, tzA = {""}, tzB = {""};
        final boolean[] proxyB = {false};
        final boolean[] torB = {false};
        final String[] errC = {""};
        final boolean[] okC = {false};
        final boolean[] v6GeoFail = {false}, v4Mismatch = {false};
        final String[] v6Code = {""};

        Runnable tA = new Runnable() {
            @Override public void run() {
                try {
                    JSONObject j = new JSONObject(
                            fetch("https://ipapi.co/json/", 9000, bag).body);
                    ipA[0] = j.optString("ip", "");
                    r.countryA = j.optString("country_name", "");
                    r.countryCodeA = validCountryCode(j.optString("country_code", ""));
                    cityA[0] = j.optString("city", "");
                    orgA[0] = j.optString("org", "");
                    asnA[0] = j.optString("asn", "");
                    tzA[0] = j.optString("timezone", "");
                    okA[0] = ipA[0].length() > 0 && r.countryA.length() > 0
                            && r.countryCodeA.length() == 2;
                    if (!okA[0]) errA[0] = "ipapi.co 返回不完整";
                } catch (Exception e) {
                    errA[0] = "ipapi.co 失败";
                }
            }
        };
        Runnable tB = new Runnable() {
            @Override public void run() {
                try {
                    JSONObject j = new JSONObject(
                            fetch("https://ipwho.is/", 9000, bag).body);
                    if (j.optBoolean("success", false)) {
                        ipB[0] = j.optString("ip", "");
                        r.countryB = j.optString("country", "");
                        r.countryCodeB = validCountryCode(j.optString("country_code", ""));
                        cityB[0] = j.optString("city", "");
                        JSONObject conn = j.optJSONObject("connection");
                        orgB[0] = conn != null ? conn.optString("isp", "") : "";
                        if (conn != null) {
                            long asnNum = conn.optLong("asn", 0);
                            asnB[0] = asnNum > 0 ? "AS" + asnNum : "";
                            typeB[0] = conn.optString("type", "");
                        }
                        JSONObject tz = j.optJSONObject("timezone");
                        tzB[0] = tz != null ? tz.optString("id", "") : "";
                        JSONObject sec = j.optJSONObject("security");
                        if (sec != null) {
                            proxyB[0] = sec.optBoolean("proxy", false)
                                    || sec.optBoolean("vpn", false)
                                    || sec.optBoolean("tor", false);
                            torB[0] = sec.optBoolean("tor", false);
                        }
                        okB[0] = ipB[0].length() > 0 && r.countryB.length() > 0
                                && r.countryCodeB.length() == 2;
                    }
                    if (!okB[0]) errB[0] = "ipwho.is 返回不完整";
                } catch (Exception e) {
                    errB[0] = "ipwho.is 失败";
                }
            }
        };
        Runnable tC = new Runnable() {
            @Override public void run() {
                try {
                    String body = fetch(
                            "https://www.cloudflare.com/cdn-cgi/trace",
                            9000, bag).body;
                    for (String line : body.split("\\n")) {
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String k = line.substring(0, eq).trim();
                        String v = line.substring(eq + 1).trim();
                        if ("ip".equals(k)) r.ipC = v;
                        else if ("loc".equals(k))
                            r.countryCodeC = validCountryCode(v);
                        else if ("colo".equals(k)) r.coloC = v;
                    }
                    // XX=未知、T1=Tor 均不算有效国家源
                    okC[0] = r.ipC.length() > 0
                            && r.countryCodeC.length() == 2
                            && !"XX".equals(r.countryCodeC);
                    if (!okC[0]) errC[0] = "Cloudflare trace 返回不完整";
                } catch (Exception e) {
                    errC[0] = "Cloudflare trace 失败";
                }
            }
        };
        Runnable tV4 = new Runnable() {
            @Override public void run() {
                try {
                    String ip = fetch("https://api4.ipify.org", 7000, bag)
                            .body.trim();
                    if (ip.matches("[0-9.]+")) r.ipv4 = ip;
                } catch (Exception ignored) {
                }
            }
        };
        Runnable tV6 = new Runnable() {
            @Override public void run() {
                try {
                    String ip = fetch("https://api6.ipify.org", 7000, bag)
                            .body.trim();
                    if (!ip.contains(":")) return; // 无 IPv6 出口,不算异常
                    r.ipv6 = ip;
                    try {
                        JSONObject j = new JSONObject(fetch(
                                "https://ipwho.is/" + ip, 9000, bag).body);
                        if (j.optBoolean("success", false)) {
                            r.ipv6Country = j.optString("country", "");
                            v6Code[0] = validCountryCode(j.optString("country_code", ""));
                        } else {
                            v6GeoFail[0] = true;
                        }
                    } catch (Exception e) {
                        v6GeoFail[0] = true;
                    }
                } catch (Exception ignored) {
                    // 无 IPv6 出口
                }
            }
        };
        Runnable tMuse = new Runnable() {
            @Override public void run() {
                try {
                    FetchResult fr = fetchManual("https://muse.ai/",
                            13000, bag);
                    r.museStatus = fr.status;
                    r.museFinalUrl = fr.finalUrl;
                    r.museColo = fr.colo;
                    r.museColoCountry = coloCountry(fr.colo);
                    String hay = (fr.finalUrl + "\n" + fr.body)
                            .toLowerCase(Locale.US);
                    for (String phrase : BLOCK_PHRASES) {
                        if (hay.contains(phrase)) { r.blocked = true; break; }
                    }
                    // 重定向链最终主机不在 muse.ai 域内 → 分流/劫持嫌疑
                    try {
                        String host = new URL(fr.finalUrl).getHost()
                                .toLowerCase(Locale.US);
                        if (!host.equals("muse.ai")
                                && !host.endsWith(".muse.ai")) {
                            r.domainBlock = true;
                            r.notes.add("muse.ai 重定向到域外主机 "
                                    + host);
                        }
                    } catch (Exception ignored) {
                    }
                } catch (Exception e) {
                    r.notes.add("Muse 页面请求失败");
                }
            }
        };

        Runnable tDns = new Runnable() {
            @Override public void run() {
                r.dnsChecked = true;
                try {
                    InetAddress[] addrs =
                            InetAddress.getAllByName("muse.ai");
                    r.dnsOk = addrs != null && addrs.length > 0;
                    if (r.dnsOk) {
                        for (InetAddress a : addrs) {
                            String ip = a.getHostAddress();
                            if (ip != null && ip.matches("[0-9.]+")) {
                                r.museResolvedIp = ip;
                                break;
                            }
                        }
                        if (r.museResolvedIp.length() == 0
                                && addrs[0].getHostAddress() != null) {
                            r.museResolvedIp =
                                    addrs[0].getHostAddress();
                        }
                        // 解析 IP 国家粗检:CDN anycast 地址,仅供参考,
                        // 不代表出口国家,不作拦截依据
                        if (r.museResolvedIp.length() > 0) {
                            try {
                                JSONObject j = new JSONObject(fetch(
                                        "https://ipwho.is/"
                                                + r.museResolvedIp,
                                        7000, bag).body);
                                if (j.optBoolean("success", false)) {
                                    r.museResolvedCountry = j.optString(
                                            "country_code", "");
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception e) {
                    r.dnsOk = false;
                }
            }
        };
        // v23 UDP 出口(STUN):QUIC/HTTP3 走 UDP,分流代理可能
        // TCP/UDP 出口不同。纯 Java DatagramSocket,无新增权限。
        // UDP 被封/超时只记未知不拦截(正向不一致证据才黄灯)。
        Runnable tUdp = new Runnable() {
            @Override public void run() {
                r.udpChecked = true;
                String ip = stunUdpExit();
                if (ip.length() > 0) {
                    r.udpIp = ip;
                    r.udpOk = true;
                }
            }
        };
        Runnable[] tasks = {tA, tB, tC, tV4, tV6, tMuse, tDns, tUdp};
        List<Future<?>> futures = new ArrayList<Future<?>>();
        for (Runnable task : tasks) {
            futures.add(CHECK_POOL.submit(task));
        }
        long deadline = SystemClock.elapsedRealtime() + CHECK_DEADLINE_MS;
        boolean timedOut = false;
        for (Future<?> f : futures) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            try {
                if (remaining > 0) {
                    f.get(remaining, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                timedOut = true;
                break;
            } catch (Exception timeoutOrError) {
                // 任务内部已各自兜底;此处超时/异常按整体超时处理
                if (!f.isDone()) {
                    timedOut = true;
                    break;
                }
            }
            if (!f.isDone()) {
                timedOut = true;
                break;
            }
        }
        if (timedOut) {
            for (Future<?> f : futures) f.cancel(true);
            // v20 超时主动断开在途连接,不等读超时自然结束
            bag.disconnectAll();
            // 超时工作线程只能写旧对象,不再与 UI 共享可变结果。
            Result timeout = new Result();
            timeout.checkedAt = System.currentTimeMillis();
            timeout.hasNetwork = r.hasNetwork;
            timeout.networkValidated = r.networkValidated;
            timeout.vpnTransport = r.vpnTransport;
            timeout.notes.add("整体检测超过 16 秒,已按黄灯处理");
            return timeout;
        }

        // v18 三源汇总:ipapi.co + ipwho.is + Cloudflare trace。
        // 绿灯至少两源成功且全部成功源国家一致;任一冲突即黄灯。
        java.util.Map<String,Integer> votes =
                new java.util.HashMap<String,Integer>();
        String[] codes = {
                okA[0] ? r.countryCodeA : "",
                okB[0] ? r.countryCodeB : "",
                okC[0] ? r.countryCodeC : ""};
        for (String code : codes) {
            if (code.length() == 2) {
                Integer n = votes.get(code);
                votes.put(code, n == null ? 1 : n + 1);
                r.sourceCount++;
            }
        }
        String consensusCode = "";
        int consensusVotes = 0;
        for (java.util.Map.Entry<String,Integer> e : votes.entrySet()) {
            if (e.getValue() > consensusVotes) {
                consensusVotes = e.getValue();
                consensusCode = e.getKey();
            }
        }
        boolean sourcesDisagree = votes.size() > 1;
        r.sourcesDisagree = sourcesDisagree;
        if (sourcesDisagree) {
            r.notes.add("三源国家不一致(ipapi " 
                    + (okA[0] ? r.countryCodeA : "失败") + " / ipwho "
                    + (okB[0] ? r.countryCodeB : "失败")
                    + " / Cloudflare "
                    + (okC[0] ? r.countryCodeC : "失败") + ")");
        }
        if (r.sourceCount < 2) {
            r.notes.add("出口国家成功源不足两源(" + r.sourceCount
                    + "/3),无法交叉确认");
        }
        if (okA[0]) {
            r.ip = ipA[0]; r.country = r.countryA;
            r.countryCode = r.countryCodeA;
            r.city = cityA[0]; r.org = orgA[0];
            r.ipOk = true;
            if (!okB[0]) r.notes.add(errB[0] + ",已用 ipapi.co");
        } else if (okB[0]) {
            r.ip = ipB[0]; r.country = r.countryB;
            r.countryCode = r.countryCodeB;
            r.city = cityB[0]; r.org = orgB[0];
            r.ipOk = true;
            r.notes.add(errA[0] + ",已用 ipwho.is");
        } else {
            r.notes.add("出口检测源均失败");
        }

        if (consensusVotes >= 2) {
            r.countryCode = consensusCode;
            if (consensusCode.equals(r.countryCodeB)
                    && r.countryB.length() > 0) r.country = r.countryB;
            else if (consensusCode.equals(r.countryCodeA)
                    && r.countryA.length() > 0) r.country = r.countryA;
        }
        if (!okC[0] && errC[0].length() > 0) r.notes.add(errC[0]);
        // 城市库误差大:不一致只提示,严格模式才拦截
        if (okA[0] && okB[0] && cityA[0].length() > 0
                && cityB[0].length() > 0
                && !cityA[0].equalsIgnoreCase(cityB[0])) {
            r.cityDisagree = true;
            r.notes.add("双源城市不一致(" + cityA[0] + " / "
                    + cityB[0] + ",城市定位仅供参考)");
        }
        String asnNormA = normalizeAsn(asnA[0]);
        String asnNormB = normalizeAsn(asnB[0]);
        if (asnNormA.length() > 0 && asnNormB.length() > 0
                && !asnNormA.equals(asnNormB)) {
            r.asnMismatch = true;
            r.notes.add("双源 ASN 不一致(" + asnNormA + " / "
                    + asnNormB + "),疑似分流或出口池跨网");
        }
        r.asn = asnNormA.length() > 0 ? asnNormA : asnNormB;
        r.connType = typeB[0];
        r.ipTimezone = tzA[0].length() > 0 ? tzA[0] : tzB[0];
        r.torSuspect = torB[0];
        r.hostingSuspect = "hosting".equalsIgnoreCase(r.connType)
                || proxyB[0];
        if (r.torSuspect) r.notes.add("疑似 Tor 出口,按黄灯拦截");
        if (r.hostingSuspect) {
            r.notes.add(proxyB[0] ? "疑似代理/VPN 出口 IP"
                    : "疑似数据中心/托管 IP");
        }

        // SIM 国家 / 设备时区(无需危险权限)
        try {
            TelephonyManager tm = (TelephonyManager)
                    ctx.getSystemService(Context.TELEPHONY_SERVICE);
            // v21 双 SIM:优先当前数据卡(active data subscription),
            // 避免默认卡与实际数据出口不一致造成 SIM 国家误报
            try {
                int subId = SubscriptionManager
                        .getActiveDataSubscriptionId();
                if (tm != null && subId != SubscriptionManager
                        .INVALID_SUBSCRIPTION_ID) {
                    TelephonyManager subTm =
                            tm.createForSubscriptionId(subId);
                    if (subTm != null) tm = subTm;
                }
            } catch (Exception ignored) {
            }
            if (tm != null) {
                String sim = tm.getSimCountryIso();
                r.simCountry = sim != null
                        ? sim.toUpperCase(Locale.US) : "";
                try { r.roaming = tm.isNetworkRoaming() ? 1 : 0; }
                catch (Exception ignored) {}
                String simOp = tm.getSimOperator();
                if (simOp != null && simOp.length() >= 3) {
                    r.simMcc = simOp.substring(0, 3);
                }
                String netOp = tm.getNetworkOperator();
                if (netOp != null && netOp.length() >= 3) {
                    r.networkMcc = netOp.substring(0, 3);
                    r.networkOperator = netOp;
                }
                String opName = tm.getNetworkOperatorName();
                if (opName != null && opName.length() > 0
                        && r.networkOperator.length() > 0) {
                    r.networkOperator = r.networkOperator + " " + opName;
                }
            }
        } catch (Exception ignored) {
        }
        r.deviceTimezone = TimeZone.getDefault().getID();
        r.travelMode = travelMode(ctx);
        if (r.roaming == 1) r.notes.add("移动网络漫游中(跳变检测放宽)");
        if (r.travelMode) r.notes.add("差旅模式中(时区/SIM/语言不一致不警告,"
                + "国家锁定只通知不拦截)");
        if (r.ipTimezone.length() > 0) {
            try {
                long nowMs = System.currentTimeMillis();
                int ipOff = TimeZone.getTimeZone(r.ipTimezone)
                        .getOffset(nowMs);
                int devOff = TimeZone.getDefault().getOffset(nowMs);
                r.tzMismatch = Math.abs(ipOff - devOff) > 3600000;
            } catch (Exception ignored) {
            }
        }
        if (r.tzMismatch && !r.travelMode) {
            r.notes.add("设备时区与出口时区不一致");
        }
        if (r.simCountry.length() > 0 && r.countryCode.length() > 0
                && !r.simCountry.equalsIgnoreCase(r.countryCode)) {
            r.simMismatch = true;
            if (!r.travelMode) {
                r.notes.add("SIM 国家(" + r.simCountry
                        + ")与出口国家不一致");
            }
        }
        if (r.dnsChecked && !r.dnsOk) r.notes.add("DNS 解析 muse.ai 失败");

        // IPv4 出口与主出口不一致时,核对 v4 国家;复核也计入全局时限。
        if (r.ipOk && r.ipv4.length() > 0 && !r.ipv4.equals(r.ip)
                && !r.ip.contains(":")) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                v4Mismatch[0] = true;
                r.notes.add("IPv4 出口国家复核超时,无法确认一致");
            } else {
                try {
                    JSONObject j = new JSONObject(fetch(
                            "https://ipwho.is/" + r.ipv4,
                            (int) Math.min(9000L, remaining), bag).body);
                    if (j.optBoolean("success", false)) {
                        String code = validCountryCode(
                                j.optString("country_code", ""));
                        if (code.length() > 0 && r.countryCode.length() > 0
                                && !code.equals(r.countryCode
                                        .toUpperCase(Locale.US))) {
                            v4Mismatch[0] = true;
                            r.notes.add("IPv4 出口国家与主出口不一致("
                                    + j.optString("country", "") + ")");
                        }
                    } else {
                        v4Mismatch[0] = true;
                        r.notes.add("IPv4 出口国家复核失败,无法确认一致");
                    }
                } catch (Exception error) {
                    v4Mismatch[0] = true;
                    r.notes.add("IPv4 出口国家复核失败或超时");
                }
            }
        }

        // IPv6 出口国家比对
        boolean v6Mismatch = false;
        if (r.ipv6.length() > 0) {
            if (v6GeoFail[0]) {
                r.notes.add("IPv6 出口国家查询失败");
            } else if (v6Code[0].length() > 0 && r.countryCode.length() > 0
                    && !v6Code[0].toUpperCase(Locale.US).equals(
                            r.countryCode.toUpperCase(Locale.US))) {
                v6Mismatch = true;
                r.notes.add("IPv6 出口国家与 IPv4 不一致("
                        + r.ipv6Country + ")");
            }
        }

        // ---- v23 出口一致性:DNS 解析器 / UDP / CGNAT / 漫游 ----
        r.strictMode = prefs(ctx).getBoolean(KEY_STRICT, false);
        if (r.cgnatLocal) {
            r.notes.add("本地地址在 CGNAT 段(运营商级 NAT),"
                    + "城市/ASN 以公网出口为准,仅解释信号");
        }
        if (r.ipOk && (isNonPublic(r.ip)
                || (r.ipv4.length() > 0 && isNonPublic(r.ipv4)))) {
            r.exitNonPublic = true;
            r.notes.add("出口地址为非公网地址(CGNAT/私有/保留段),"
                    + "地理定位不可靠");
        }
        // DNS 解析器:私有/CGNAT=隧道或内网解析;知名 anycast
        // (8.8.8.8/1.1.1.1 等)国家定位无意义,只提示不判;
        // 其余公网解析器查国家/ASN:在不支持地区=分流嫌疑黄灯,
        // 在另一支持国家=提示(严格模式拦截)。ECS/NSID 无公开
        // API 且 Private DNS 下原始查询不代表实际解析,不做。
        if (r.dnsServers.length() > 0 && r.countryCode.length() == 2) {
            String probeDns = "";
            boolean anycastDns = false, internalDns = false;
            for (String dns : r.dnsServers.split(",")) {
                if (isNonPublic(dns)) internalDns = true;
                else if (isKnownAnycastDns(dns)) anycastDns = true;
                else if (probeDns.length() == 0) probeDns = dns;
            }
            if (probeDns.length() == 0) {
                r.notes.add("DNS 解析器:" + r.dnsServers
                        + (internalDns ? "(内网/隧道解析)"
                                : anycastDns ? "(公共 anycast,国家不判)"
                                        : ""));
            } else {
                long remDns = deadline - SystemClock.elapsedRealtime();
                if (remDns > 1500) {
                    try {
                        JSONObject j = new JSONObject(fetch(
                                "https://ipwho.is/" + probeDns,
                                (int) Math.min(6000L, remDns), bag).body);
                        if (j.optBoolean("success", false)) {
                            r.dnsServerCountry = validCountryCode(
                                    j.optString("country_code", ""));
                            JSONObject conn = j.optJSONObject("connection");
                            long dn = conn != null
                                    ? conn.optLong("asn", 0) : 0;
                            r.dnsServerAsn = dn > 0 ? "AS" + dn : "";
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (r.dnsServerCountry.length() == 2
                        && !r.dnsServerCountry.equals(
                                r.countryCode.toUpperCase(Locale.US))
                        && !(r.dnsServerAsn.length() > 0
                                && r.dnsServerAsn.equals(r.asn))) {
                    if (isUnsupportedColo(r.dnsServerCountry)) {
                        r.dnsBlock = true;
                        r.notes.add("DNS 解析器 " + probeDns + " 位于"
                                + r.dnsServerCountry
                                + "(不支持地区),与出口 "
                                + r.countryCode + " 不一致,疑似 DNS 分流");
                    } else {
                        r.dnsMismatch = true;
                        r.notes.add("DNS 解析器 " + probeDns + " 位于"
                                + r.dnsServerCountry + ",与出口 "
                                + r.countryCode + " 不一致"
                                + (r.strictMode ? ",严格模式拦截"
                                        : ",仅提示"));
                    }
                } else if (r.dnsServerCountry.length() == 2) {
                    r.notes.add("DNS 解析器与出口同国("
                            + r.dnsServerCountry + ")");
                } else {
                    r.notes.add("DNS 解析器 " + probeDns
                            + " 国家未取到,仅提示");
                }
            }
        }
        // UDP 出口国家:与 TCP 主出口比对,确认不一致才黄灯
        if (r.udpOk && r.countryCode.length() == 2) {
            if (r.udpIp.equals(r.ip) || r.udpIp.equals(r.ipv4)) {
                r.notes.add("UDP 出口与 TCP 出口一致("
                        + maskIp(r.udpIp) + ")");
            } else {
                long remUdp = deadline - SystemClock.elapsedRealtime();
                if (remUdp > 1500) {
                    try {
                        JSONObject j = new JSONObject(fetch(
                                "https://ipwho.is/" + r.udpIp,
                                (int) Math.min(6000L, remUdp), bag).body);
                        if (j.optBoolean("success", false)) {
                            r.udpCountry = validCountryCode(
                                    j.optString("country_code", ""));
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (r.udpCountry.length() == 2
                        && !r.udpCountry.equals(
                                r.countryCode.toUpperCase(Locale.US))) {
                    r.udpMismatch = true;
                    r.notes.add("UDP 出口 " + maskIp(r.udpIp) + " 位于"
                            + r.udpCountry + ",与 TCP 出口 "
                            + r.countryCode
                            + " 不一致,疑似 UDP/QUIC 分流");
                } else if (r.udpCountry.length() == 2) {
                    r.notes.add("UDP 出口与 TCP 出口同国("
                            + r.udpCountry + ",地址不同属 NAT 池常见)");
                } else {
                    r.notes.add("UDP 出口 " + maskIp(r.udpIp)
                            + " 国家未取到,仅提示");
                }
            }
        } else if (r.udpChecked) {
            r.notes.add("UDP 出口未取到(STUN 超时/UDP 受限,仅提示)");
        }
        // IPv6 前缀级:临时地址轮换只比 /64 前缀,不因地址变化报警
        if (r.ipv6.length() > 0) {
            r.ipv6Prefix = ipv6Prefix64(r.ipv6);
            SharedPreferences pp = prefs(ctx);
            String prevAddr = pp.getString(KEY_IPV6_ADDR, "");
            String prevPrefix = pp.getString(KEY_IPV6_PREFIX, "");
            if (r.ipv6Prefix.length() > 0 && prevPrefix.length() > 0
                    && !prevAddr.equals(r.ipv6)) {
                r.notes.add(r.ipv6Prefix.equals(prevPrefix)
                        ? "IPv6 地址变化但 /64 前缀一致(临时地址轮换)"
                        : "IPv6 /64 前缀已变化(国家一致性仍按上方判定)");
            }
        }
        // 漫游 Home Routing:出口回 SIM 母国属常见,不放松锁定/
        // 跳变判定,只解释 SIM/漫游地与出口不一致
        if (r.roaming == 1 && r.simCountry.length() > 0
                && r.simCountry.equalsIgnoreCase(r.countryCode)
                && r.simMcc.length() > 0 && r.networkMcc.length() > 0
                && !r.simMcc.equals(r.networkMcc)) {
            r.homeRouting = true;
            r.notes.add("漫游中出口回 SIM 母国(" + r.simCountry
                    + "),疑似 Home Routing,以出口国家为准");
        }

        // v18 RIPEstat BGP 核验:出口 IP 的实际宣告 ASN 与情报源 ASN
        // 是否一致。结果按 IP 缓存 6 小时,减少第三方查询。
        if (r.ipOk && r.ip.length() > 0) {
            SharedPreferences rp = prefs(ctx);
            long ripeAge = System.currentTimeMillis()
                    - rp.getLong(KEY_RIPE_CACHE_MS, 0);
            if (r.ip.equals(rp.getString(KEY_RIPE_CACHE_IP, ""))
                    && ripeAge >= 0 && ripeAge < 6L * 3600 * 1000) {
                r.ripeAsns = rp.getString(KEY_RIPE_CACHE_ASNS, "");
                r.ripePrefix = rp.getString(KEY_RIPE_CACHE_PREFIX, "");
                r.ripeOk = r.ripeAsns.length() > 0;
            } else {
                long remaining = deadline
                        - SystemClock.elapsedRealtime();
                if (remaining > 1500) {
                    try {
                        String url = "https://stat.ripe.net/data/"
                                + "network-info/data.json?resource="
                                + java.net.URLEncoder.encode(r.ip, "UTF-8")
                                + "&sourceapp=muse-region-check";
                        JSONObject j = new JSONObject(fetch(url,
                                (int) Math.min(8000L, remaining),
                                bag).body);
                        JSONObject data = j.optJSONObject("data");
                        JSONArray arr = data != null
                                ? data.optJSONArray("asns") : null;
                        StringBuilder sb = new StringBuilder();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                String n = normalizeAsn(
                                        arr.optString(i, ""));
                                if (n.length() > 0) {
                                    if (sb.length() > 0) sb.append(",");
                                    sb.append(n);
                                }
                            }
                        }
                        r.ripeAsns = sb.toString();
                        r.ripePrefix = data != null
                                ? data.optString("prefix", "") : "";
                        r.ripeOk = r.ripeAsns.length() > 0;
                        if (r.ripeOk) {
                            rp.edit().putString(KEY_RIPE_CACHE_IP, r.ip)
                                    .putString(KEY_RIPE_CACHE_ASNS,
                                            r.ripeAsns)
                                    .putString(KEY_RIPE_CACHE_PREFIX,
                                            r.ripePrefix)
                                    .putLong(KEY_RIPE_CACHE_MS,
                                            System.currentTimeMillis())
                                    .apply();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            if (r.ripeOk && r.asn.length() > 0) {
                boolean match = false;
                for (String a : r.ripeAsns.split(",")) {
                    if (a.equals(r.asn)) match = true;
                }
                if (!match) {
                    r.asnMismatch = true;
                    r.notes.add("RIPE BGP 宣告 ASN(" + r.ripeAsns
                            + ")与情报源 ASN(" + r.asn + ")不一致");
                }
            } else if (!r.ripeOk) {
                r.notes.add("RIPE ASN 核验未取到结果");
                // 双源 ASN 已一致时可由双源互证;否则无法确认 ASN
                if (!(asnNormA.length() > 0
                        && asnNormA.equals(asnNormB))) {
                    r.asnMismatch = true;
                }
            }
            if (r.asn.length() == 0) {
                r.asnMismatch = true;
                r.notes.add("出口 ASN 未知,无法确认出口网络");
            }
        }

        // v4:锁定国家 / 国家跳变 / 严格模式
        SharedPreferences p = prefs(ctx);
        r.lockCode = p.getString(KEY_LOCK_CODE, "");
        r.lockName = p.getString(KEY_LOCK_NAME, "");
        r.strictMode = p.getBoolean(KEY_STRICT, false);
        r.prevAsn = p.getString(KEY_ASN, "");
        r.prevLockDev = p.getBoolean(KEY_LOCK_DEV, false);
        String curCode = r.countryCode.toUpperCase(Locale.US);
        if (r.lockCode.length() > 0 && r.ipOk
                && curCode.length() > 0
                && !curCode.equals(r.lockCode)) {
            if (r.travelMode) {
                r.lockDeviationTravel = true;
                r.notes.add("差旅模式:出口偏离锁定国家 " + r.lockCode
                        + "→" + curCode + "(只通知不拦截)");
            } else {
                r.lockDeviation = true;
                r.notes.add("出口偏离锁定国家 " + r.lockCode
                        + "→" + curCode);
            }
        }
        r.lockAsns = p.getString(KEY_LOCK_ASNS, "");
        r.prevAsnLockDev = p.getBoolean(KEY_ASN_LOCK_DEV, false);
        if (r.lockAsns.length() > 0 && r.ipOk && r.asn.length() > 0) {
            boolean inLock = false;
            for (String a : r.lockAsns.split(",")) {
                if (a.trim().equals(r.asn)) inLock = true;
            }
            if (!inLock) {
                if (r.travelMode) {
                    r.notes.add("差旅模式:出口 ASN 偏离锁定 "
                            + r.lockAsns + "→" + r.asn
                            + "(只通知不拦截)");
                } else {
                    r.asnLockDeviation = true;
                    r.notes.add("出口 ASN 偏离锁定 " + r.lockAsns
                            + "→" + r.asn);
                }
            }
        }
        // v19 离线情报:OpenASN ASN 分类 + Tor 官方出口名单(全本地查询)
        OfflineIntel.maybeUpdate(ctx);
        r.intelMissing = !OfflineIntel.hasData(ctx);
        if (r.intelMissing) {
            r.notes.add("离线 IP 情报无数据,无法确认出口网络类型");
        }
        r.torListHit = OfflineIntel.isTorExit(ctx, r.ip)
                || OfflineIntel.isTorExit(ctx, r.ipv4);
        if (r.torListHit) {
            r.torSuspect = true;
            r.notes.add("出口 IP 命中 Tor 官方出口名单,按黄灯拦截");
        }
        long asnNum = 0;
        try {
            asnNum = Long.parseLong(r.asn.replace("AS", ""));
        } catch (Exception ignored) {
        }
        r.offlineCode = asnNum > 0
                ? OfflineIntel.lookupAsn(ctx, asnNum) : -1;
        if (r.offlineCode >= 0) {
            r.offlineCategory =
                    OfflineIntel.categoryName(r.offlineCode);
            r.offlineRisky = OfflineIntel.isRisky(r.offlineCode);
            r.offlineUnknown =
                    !OfflineIntel.isAccess(r.offlineCode)
                    && !r.offlineRisky;
            // 冲突取严:在线源说 hosting/proxy 而离线说 ISP,
            // 或反之,都按风险处理(hostingSuspect 已含在线信号)
            boolean lockedAsn = r.lockAsns.length() > 0
                    && ("," + r.lockAsns + ",")
                            .contains("," + r.asn + ",");
            if (r.offlineRisky && !lockedAsn && !r.travelMode) {
                r.riskBlock = true;
                r.notes.add("离线分类:出口 ASN 为"
                        + r.offlineCategory
                        + "网络且未锁定该 ASN,按黄灯拦截"
                        + "(确认是常用出口后点一键设置锁定 ASN)");
            } else if (r.offlineRisky && lockedAsn) {
                r.notes.add("离线分类:" + r.offlineCategory
                        + "网络,已锁定该 ASN 故放行此项");
            } else if (r.offlineRisky && r.travelMode) {
                r.notes.add("差旅模式:出口为" + r.offlineCategory
                        + "网络(只通知不拦截)");
            } else if (OfflineIntel.isAccess(r.offlineCode)) {
                r.notes.add("离线分类:" + r.offlineCategory
                        + "(未见基础设施信号)");
            } else {
                r.notes.add("离线分类:" + r.offlineCategory
                        + ",非典型接入网"
                        + (r.strictMode ? ",严格模式拦截" : ",仅提示"));
            }
            if (r.hostingSuspect
                    && OfflineIntel.isAccess(r.offlineCode)) {
                r.notes.add("在线源与离线分类冲突(在线疑似托管/代理),"
                        + "按更严格信号处理");
            }
        } else if (r.ipOk && asnNum > 0) {
            r.offlineUnknown = true;
            r.offlineCategory = "未知";
            r.notes.add("离线分类:出口 ASN 不在 OpenASN 表中"
                    + (r.strictMode ? ",严格模式拦截" : ",仅提示"));
        }
        applyJumpLogic(ctx, r, curCode);
        boolean warnBlock = r.strictMode && (r.hostingSuspect
                || r.cityDisagree || r.offlineUnknown || r.dnsMismatch
                || (!r.travelMode && (r.tzMismatch || r.simMismatch)));
        if (warnBlock) r.notes.add("严格模式:环境警告按黄灯拦截");

        // ---- v7:VPN 隧道 / 语言 / 系统代理 / ASN 突变 / colo 核对 ----
        r.requireVpn = p.getBoolean(KEY_REQUIRE_VPN, false);
        r.vpnBaselineSeen = p.getBoolean(KEY_VPN_BASELINE, false)
                || r.vpnTransport;
        r.prevVpnDown = p.getBoolean(KEY_VPN_DOWN, false);
        r.vpnDown = r.requireVpn && r.hasNetwork && !r.vpnTransport;
        if (r.vpnDown) {
            r.notes.add("本检测应用未走 VPN(已要求,当前默认网络直连)");
        } else if (!r.requireVpn && r.vpnBaselineSeen
                && r.hasNetwork && !r.vpnTransport) {
            r.notes.add("本检测应用当前未走 VPN(平时走 VPN;"
                    + "路由器侧代理可忽略)");
        }
        if (r.requireVpn || r.vpnTransport) {
            r.notes.add("Muse 应用实际路由无法由本检测单独证明");
        }
        // 系统语言与出口国家常用语言
        Locale loc = Locale.getDefault();
        r.localeTag = loc.toLanguageTag();
        r.localeMismatch = !r.travelMode
                && localeMismatch(loc.getLanguage(), curCode);
        if (r.localeMismatch) {
            r.notes.add("系统语言(" + r.localeTag
                    + ")与出口国家常用语言明显不符");
        }
        if (r.systemProxy.length() > 0) {
            r.notes.add("检测到系统代理 " + r.systemProxy
                    + "(确认与预期出口一致)");
        }
        // ASN/IP 类型突变:hosting 与非 hosting 互变
        r.prevConnType = p.getString(KEY_CONN_TYPE, "");
        if (r.prevConnType.length() > 0 && r.connType.length() > 0
                && isHostingType(r.prevConnType)
                        != isHostingType(r.connType)) {
            r.asnTypeMutation = true;
            r.notes.add("出口 IP 类型突变 " + r.prevConnType
                    + "→" + r.connType);
        }
        // 突变与国家跳变联动加权:两者叠加才拦截,单独突变只告警
        r.mutationBlock = r.asnTypeMutation
                && (r.jumpHold || r.jumps24h > 0);
        if (r.mutationBlock) {
            r.notes.add("IP 类型突变叠加国家跳变,按黄灯拦截");
        }
        // cf-ray colo 在不支持地区而出口结论支持 → 分流嫌疑,黄灯
        if (r.museColoCountry.length() > 0
                && isUnsupportedColo(r.museColoCountry)
                && !isUnsupportedColo(curCode)) {
            r.domainBlock = true;
            r.notes.add("muse.ai 连接落点机房 " + r.museColo
                    + "(" + r.museColoCountry
                    + ")与出口国家不一致,疑似分流");
        } else if (r.museColoCountry.length() > 0
                && curCode.length() > 0
                && !r.museColoCountry.equals(curCode)) {
            r.notes.add("muse.ai 机房 " + r.museColo + "("
                    + r.museColoCountry + ")与出口国家不同"
                    + "(CDN 就近调度常见,仅提示)");
        }

        if (r.blocked || r.lockDeviation) {
            r.state = STATE_RED;
        } else if (r.ipOk
                && r.museStatus >= 200 && r.museStatus < 400
                && r.hasNetwork && r.networkValidated
                && r.sourceCount >= 2 && consensusVotes >= 2
                && !sourcesDisagree && !r.asnMismatch
                && !r.asnLockDeviation && !r.torSuspect
                && !r.riskBlock && !r.torListHit && !r.intelMissing
                && !v6Mismatch && !v4Mismatch[0]
                && !v6GeoFail[0] && !r.jumpHold && !warnBlock
                && !r.vpnDown && !r.domainBlock && !r.mutationBlock
                && !r.dnsBlock && !r.udpMismatch && !r.exitNonPublic
                && (!r.dnsChecked || r.dnsOk)) {
            r.state = STATE_GREEN;
        } else {
            r.state = STATE_YELLOW;
            if (r.museStatus >= 400) {
                r.notes.add("Muse 页面状态 " + r.museStatus);
            }
        }
        return r;
    }

    // ---- v23 出口一致性辅助 ----
    private static int[] parseV4(String ip) {
        if (ip == null) return null;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return null;
        int[] o = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                o[i] = Integer.parseInt(parts[i]);
                if (o[i] < 0 || o[i] > 255) return null;
            }
        } catch (Exception e) {
            return null;
        }
        return o;
    }

    private static boolean isCgnat(String ip) {
        int[] o = parseV4(ip);
        return o != null && o[0] == 100 && o[1] >= 64 && o[1] <= 127;
    }

    /** 私有/CGNAT/链路本地/保留/基准测试段,非公网出口。 */
    private static boolean isNonPublic(String ip) {
        if (ip == null || ip.length() == 0) return true;
        String v = ip.trim().toLowerCase(Locale.US);
        if (v.contains(":")) {
            return v.equals("::1") || v.startsWith("fe8")
                    || v.startsWith("fe9") || v.startsWith("fea")
                    || v.startsWith("feb") || v.startsWith("fc")
                    || v.startsWith("fd") || v.startsWith("2001:db8")
                    || v.startsWith("ff");
        }
        int[] o = parseV4(v);
        if (o == null) return true;
        return o[0] == 10 || o[0] == 127 || o[0] == 0
                || (o[0] == 172 && o[1] >= 16 && o[1] <= 31)
                || (o[0] == 192 && o[1] == 168)
                || (o[0] == 169 && o[1] == 254)
                || (o[0] == 100 && o[1] >= 64 && o[1] <= 127)
                || (o[0] == 198 && (o[1] == 18 || o[1] == 19))
                || (o[0] == 192 && o[1] == 0)
                || o[0] >= 224;
    }

    private static boolean isKnownAnycastDns(String ip) {
        return "8.8.8.8".equals(ip) || "8.8.4.4".equals(ip)
                || "1.1.1.1".equals(ip) || "1.0.0.1".equals(ip)
                || "9.9.9.9".equals(ip) || "149.112.112.112".equals(ip)
                || "208.67.222.222".equals(ip)
                || "208.67.220.220".equals(ip)
                || "94.140.14.14".equals(ip) || "94.140.15.15".equals(ip)
                || "2606:4700:4700::1111".equals(ip)
                || "2606:4700:4700::1001".equals(ip)
                || "2001:4860:4860::8888".equals(ip)
                || "2001:4860:4860::8844".equals(ip);
    }

    private static String ipv6Prefix64(String ip) {
        try {
            byte[] b = InetAddress.getByName(ip).getAddress();
            if (b.length != 16) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i += 2) {
                if (sb.length() > 0) sb.append(":");
                sb.append(Integer.toHexString(
                        ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff)));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** STUN Binding 请求取 UDP 出口 IP;失败返回空(不拦截)。 */
    private static String stunUdpExit() {
        String[][] servers = {
                {"stun.cloudflare.com", "3478"},
                {"stun.l.google.com", "19302"}};
        for (String[] srv : servers) {
            DatagramSocket sock = null;
            try {
                byte[] tid = new byte[12];
                new SecureRandom().nextBytes(tid);
                byte[] req = new byte[20];
                req[0] = 0; req[1] = 1; // Binding Request
                req[2] = 0; req[3] = 0; // length
                req[4] = 0x21; req[5] = 0x12;
                req[6] = (byte) 0xA4; req[7] = 0x42;
                System.arraycopy(tid, 0, req, 8, 12);
                InetAddress addr = InetAddress.getByName(srv[0]);
                int port = Integer.parseInt(srv[1]);
                sock = new DatagramSocket();
                sock.setSoTimeout(2500);
                sock.send(new DatagramPacket(req, req.length,
                        addr, port));
                byte[] buf = new byte[512];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                sock.receive(resp);
                int len = resp.getLength();
                if (len < 20 || buf[0] != 1 || buf[1] != 1) continue;
                int msgLen = ((buf[2] & 0xff) << 8) | (buf[3] & 0xff);
                int end = Math.min(len, 20 + msgLen);
                int off = 20;
                String mapped = "";
                while (off + 4 <= end) {
                    int type = ((buf[off] & 0xff) << 8)
                            | (buf[off + 1] & 0xff);
                    int alen = ((buf[off + 2] & 0xff) << 8)
                            | (buf[off + 3] & 0xff);
                    int v = off + 4;
                    if (v + alen > end) break;
                    if ((type == 0x0020 || type == 0x0001)
                            && alen >= 8) {
                        int family = buf[v + 1] & 0xff;
                        boolean xor = type == 0x0020;
                        if (family == 1 && alen >= 8) {
                            int[] o = new int[4];
                            for (int i = 0; i < 4; i++) {
                                int b = buf[v + 4 + i] & 0xff;
                                if (xor) b ^= req[4 + i] & 0xff;
                                o[i] = b;
                            }
                            mapped = o[0] + "." + o[1] + "."
                                    + o[2] + "." + o[3];
                        } else if (family == 2 && alen >= 20) {
                            byte[] raw = new byte[16];
                            for (int i = 0; i < 16; i++) {
                                int b = buf[v + 4 + i] & 0xff;
                                if (xor) {
                                    int k = i < 4 ? req[4 + i] & 0xff
                                            : tid[i - 4] & 0xff;
                                    b ^= k;
                                }
                                raw[i] = (byte) b;
                            }
                            mapped = InetAddress.getByAddress(raw)
                                    .getHostAddress();
                        }
                        if (type == 0x0020 && mapped.length() > 0) {
                            return mapped;
                        }
                    }
                    off = v + ((alen + 3) & ~3);
                }
                if (mapped.length() > 0) return mapped;
            } catch (Exception ignored) {
            } finally {
                if (sock != null) sock.close();
            }
        }
        return "";
    }

    /** 国家跳变:1h 内 ≥2 个国家→hold;连续 2 次(间隔≥1 分钟)一致恢复。 */
    private static void applyJumpLogic(Context ctx, Result r,
                                       String curCode) {
        SharedPreferences p = prefs(ctx);
        long now = System.currentTimeMillis();
        Set<String> codes1h = new HashSet<String>();
        int jumps = 0;
        String prevCode = "";
        String history = p.getString(KEY_HISTORY, "");
        List<String[]> entries = new ArrayList<String[]>();
        if (history != null && history.length() > 0) {
            for (String line : history.split("\n")) {
                String[] f = line.split("\\|", -1);
                if (f.length >= 7) entries.add(f); // v4 格式含 code|epoch
            }
        }
        // entries 新→旧;统计 24h 跳变与 1h 国家集合
        for (int i = entries.size() - 1; i >= 0; i--) {
            String[] f = entries.get(i);
            long ts;
            try { ts = Long.parseLong(f[6]); }
            catch (Exception e) { continue; }
            String code = f[5].toUpperCase(Locale.US);
            if (code.length() == 0) continue;
            if (now - ts <= 24L * 3600 * 1000) {
                if (prevCode.length() > 0 && !code.equals(prevCode)) {
                    jumps++;
                }
                prevCode = code;
            }
            if (now - ts <= 3600000) codes1h.add(code);
        }
        if (curCode.length() > 0) {
            codes1h.add(curCode);
            if (prevCode.length() > 0 && !curCode.equals(prevCode)) {
                jumps++;
            }
        }
        r.jumps24h = jumps;

        // 最近一条历史的国家与时间:只有刚发生跳变才新触发,
        // 避免 hold 解除后被 1 小时窗口内的旧记录反复触发
        String lastCode = "";
        long lastTs = 0;
        if (!entries.isEmpty()) {
            String[] f = entries.get(0);
            lastCode = f[5].toUpperCase(Locale.US);
            try { lastTs = Long.parseLong(f[6]); }
            catch (Exception ignored) {}
        }
        boolean recentJump = curCode.length() > 0
                && lastCode.length() > 0 && !curCode.equals(lastCode)
                && now - lastTs <= 3600000;
        boolean hold = p.getBoolean(KEY_JUMP_HOLD, false);
        // v8 同 ASN 豁免:运营商网关池国家变化只通知不拦截;
        // 漫游时同 ASN 或同运营商(MCC-MNC)均豁免
        if (recentJump && !entries.isEmpty()) {
            String[] lf = entries.get(0);
            String lastAsn = lf.length > 7 ? lf[7] : "";
            String lastOp = lf.length > 9 ? lf[9] : "";
            boolean sameAsn = r.asn.length() > 0
                    && r.asn.equals(lastAsn);
            boolean sameOp = r.networkOperator.length() > 0
                    && lastOp.length() > 0
                    && r.networkOperator.split(" ")[0]
                            .equals(lastOp.split(" ")[0]);
            if (sameAsn || (r.roaming == 1 && sameOp)) {
                r.jumpExempt = true;
                r.jumpExemptReason = lastCode + "→" + curCode
                        + (sameAsn ? "，同 ASN " + r.asn
                                : "，漫游同运营商 " + r.networkOperator);
                r.notes.add("国家变化已豁免(" + r.jumpExemptReason
                        + ",只通知不拦截)");
                recentJump = false;
                if (hold) {
                    hold = false;
                    p.edit().putBoolean(KEY_JUMP_HOLD, false)
                            .putInt(KEY_STABLE_COUNT, 0).apply();
                }
            }
        }
        if (recentJump && codes1h.size() >= 2 && !hold) {
            hold = true;
            r.jumpNew = true;
            p.edit().putBoolean(KEY_JUMP_HOLD, true)
                    .putString(KEY_STABLE_CODE, curCode)
                    .putInt(KEY_STABLE_COUNT, 1)
                    .putLong(KEY_STABLE_MS, now).apply();
            r.notes.add("1 小时内出口国家跳变(" + codes1h.size()
                    + " 个国家)");
        } else if (hold && curCode.length() > 0) {
            String stable = p.getString(KEY_STABLE_CODE, "");
            int count = p.getInt(KEY_STABLE_COUNT, 0);
            long stableMs = p.getLong(KEY_STABLE_MS, 0);
            if (!curCode.equals(stable)) {
                p.edit().putString(KEY_STABLE_CODE, curCode)
                        .putInt(KEY_STABLE_COUNT, 1)
                        .putLong(KEY_STABLE_MS, now).apply();
                r.notes.add("出口国家仍在跳变,等待稳定");
            } else if (now - stableMs >= 60000) {
                count++;
                if (count >= 2) {
                    hold = false;
                    p.edit().putBoolean(KEY_JUMP_HOLD, false)
                            .putInt(KEY_STABLE_COUNT, 0).apply();
                    r.notes.add("出口国家已稳定,跳变拦截解除");
                } else {
                    p.edit().putInt(KEY_STABLE_COUNT, count)
                            .putLong(KEY_STABLE_MS, now).apply();
                    r.notes.add("出口国家稳定确认中(" + count + "/2)");
                }
            } else {
                r.notes.add("出口国家跳变拦截中,等待下一次确认");
            }
        }
        r.jumpHold = hold;
    }

    public static String lockCode(Context ctx) {
        return prefs(ctx).getString(KEY_LOCK_CODE, "");
    }

    public static String lockName(Context ctx) {
        return prefs(ctx).getString(KEY_LOCK_NAME, "");
    }

    public static void setLock(Context ctx, String code, String name) {
        prefs(ctx).edit().putString(KEY_LOCK_CODE, code)
                .putString(KEY_LOCK_NAME, name).apply();
    }

    public static boolean strictMode(Context ctx) {
        return prefs(ctx).getBoolean(KEY_STRICT, false);
    }

    public static void setStrictMode(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_STRICT, on).apply();
    }

    public static boolean requireVpn(Context ctx) {
        return prefs(ctx).getBoolean(KEY_REQUIRE_VPN, false);
    }

    public static void setRequireVpn(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_REQUIRE_VPN, on).apply();
    }

    /** v10 打开 Muse 优先方式:false=Muse 应用优先(默认),true=Chrome 优先。 */
    public static boolean openChromeFirst(Context ctx) {
        return prefs(ctx).getBoolean(KEY_OPEN_CHROME_FIRST, false);
    }

    public static void setOpenChromeFirst(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_OPEN_CHROME_FIRST, on).apply();
    }

    /** v11 手动指定的 Muse 应用包名(空=未指定,走自动识别)。 */
    public static String manualMusePkg(Context ctx) {
        return prefs(ctx).getString(KEY_MUSE_PKG, "");
    }

    public static void setManualMusePkg(Context ctx, String pkg) {
        prefs(ctx).edit().putString(KEY_MUSE_PKG,
                pkg == null ? "" : pkg).apply();
    }

    /** v12 打开前实时复检:默认开,点「打开 Muse」先全新检测。 */
    public static boolean openRecheck(Context ctx) {
        return prefs(ctx).getBoolean(KEY_OPEN_RECHECK, true);
    }

    public static void setOpenRecheck(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_OPEN_RECHECK, on).apply();
    }

    /** v12 前台加密监测:默认开,目标在前台时每 30 秒检测。 */
    public static boolean fastMonitor(Context ctx) {
        return prefs(ctx).getBoolean(KEY_FAST_MONITOR, true);
    }

    public static void setFastMonitor(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_FAST_MONITOR, on).apply();
    }

    /** v13 息屏自动关闭 Muse:默认开,息屏即强停全部拦截目标。 */
    public static boolean screenOffStop(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SCREEN_OFF_STOP, true);
    }

    public static void setScreenOffStop(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_SCREEN_OFF_STOP, on).apply();
    }

    private static boolean isHostingType(String type) {
        return "hosting".equalsIgnoreCase(type);
    }

    /** colo 国家是否属常见不支持地区(仅用于分流嫌疑判断)。 */
    private static boolean isUnsupportedColo(String code) {
        return "CN".equals(code) || "HK".equals(code)
                || "MO".equals(code);
    }

    /** 出口国家常用语言粗表;不在表内不判断。 */
    private static boolean localeMismatch(String lang, String code) {
        if (lang == null || code == null || code.length() == 0) {
            return false;
        }
        String langs;
        if ("JP".equals(code)) langs = "ja";
        else if ("KR".equals(code)) langs = "ko";
        else if ("CN".equals(code) || "TW".equals(code)
                || "HK".equals(code) || "MO".equals(code)) langs = "zh";
        else if ("SG".equals(code)) langs = "en,zh,ms,ta";
        else if ("US".equals(code) || "GB".equals(code)
                || "AU".equals(code) || "CA".equals(code)
                || "NZ".equals(code) || "IE".equals(code)) langs = "en";
        else if ("DE".equals(code) || "AT".equals(code)
                || "CH".equals(code)) langs = "de,fr,it";
        else if ("FR".equals(code) || "BE".equals(code)) langs = "fr,nl";
        else if ("NL".equals(code)) langs = "nl,en";
        else if ("IN".equals(code)) langs = "en,hi";
        else return false;
        for (String l : langs.split(",")) {
            if (l.equals(lang)) return false;
        }
        return true;
    }

    /** Cloudflare 机房代码→国家粗表(常见亚太/欧美);未知返回空。 */
    private static String coloCountry(String colo) {
        if (colo == null || colo.length() == 0) return "";
        String[][] map = {
            {"NRT", "JP"}, {"KIX", "JP"}, {"HND", "JP"},
            {"SIN", "SG"}, {"HKG", "HK"}, {"TPE", "TW"},
            {"ICN", "KR"}, {"PVG", "CN"}, {"PEK", "CN"},
            {"CAN", "CN"}, {"SZX", "CN"}, {"MFM", "MO"},
            {"BKK", "TH"}, {"KUL", "MY"}, {"CGK", "ID"},
            {"MNL", "PH"}, {"HAN", "VN"}, {"SGN", "VN"},
            {"DEL", "IN"}, {"BOM", "IN"}, {"SYD", "AU"},
            {"MEL", "AU"}, {"LAX", "US"}, {"SFO", "US"},
            {"SEA", "US"}, {"ORD", "US"}, {"DFW", "US"},
            {"IAD", "US"}, {"EWR", "US"}, {"JFK", "US"},
            {"YYZ", "CA"}, {"YVR", "CA"}, {"LHR", "GB"},
            {"FRA", "DE"}, {"CDG", "FR"}, {"AMS", "NL"},
            {"ZRH", "CH"}, {"MAD", "ES"}, {"MXP", "IT"},
            {"ARN", "SE"}, {"WAW", "PL"}, {"PRG", "CZ"},
        };
        for (String[] e : map) {
            if (e[0].equals(colo)) return e[1];
        }
        return "";
    }

    private static class FetchResult {
        int status;
        String body = "";
        String finalUrl = "";
        String colo = ""; // cf-ray 机房代码
    }

    /**
     * 手动跟随重定向(最多 5 跳),记录最终 URL 与 cf-ray 机房,
     * 用于核对 muse.ai 连接落点与出口结论是否一致(分流检测)。
     * 注:应用层只能看到响应头与重定向链,看不到浏览器 WebRTC 泄漏。
     */
    private static FetchResult fetchManual(String urlStr, int timeoutMs,
                                           ConnBag bag)
            throws Exception {
        String current = urlStr;
        for (int hop = 0; hop <= 5; hop++) {
            URL hopUrl = new URL(current);
            String hopHost = hopUrl.getHost() == null ? ""
                    : hopUrl.getHost().toLowerCase(Locale.US);
            if (!"https".equalsIgnoreCase(hopUrl.getProtocol())
                    || !(hopHost.equals("muse.ai")
                    || hopHost.endsWith(".muse.ai"))) {
                // 逐跳校验:域外/非 https 不发请求,返回该落点
                // 由调用方按域外主机黄灯处理。
                FetchResult blocked = new FetchResult();
                blocked.status = 302;
                blocked.finalUrl = current;
                blocked.body = "";
                return blocked;
            }
            HttpURLConnection conn = (HttpURLConnection)
                    hopUrl.openConnection();
            if (bag != null) bag.add(conn);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", userAgent());
            conn.setRequestProperty("Accept-Language",
                    "zh-CN,zh;q=0.9,en;q=0.8");
            try {
                int status = conn.getResponseCode();
                String ray = conn.getHeaderField("cf-ray");
                String colo = "";
                if (ray != null && ray.contains("-")) {
                    colo = ray.substring(ray.lastIndexOf('-') + 1)
                            .trim().toUpperCase(Locale.US);
                }
                if (status >= 300 && status < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc != null && loc.length() > 0 && hop < 5) {
                        current = new URL(new URL(current), loc)
                                .toString();
                        continue;
                    }
                }
                FetchResult fr = new FetchResult();
                fr.status = status;
                fr.finalUrl = current;
                fr.colo = colo;
                InputStream in = status >= 400
                        ? conn.getErrorStream() : conn.getInputStream();
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(in, "UTF-8"));
                    char[] buf = new char[8192];
                    int n;
                    while ((n = br.read(buf)) > 0
                            && sb.length() < 300000) {
                        sb.append(buf, 0, n);
                    }
                    br.close();
                }
                fr.body = sb.toString();
                return fr;
            } finally {
                if (bag != null) bag.remove(conn);
                conn.disconnect();
            }
        }
        throw new Exception("重定向次数过多");
    }

    /** v21 429 熔断检查:冷却期内直接失败,不打该源(其余源照常)。 */
    private static void checkHostCooldown(String host) throws Exception {
        synchronized (hostCooldownUntilMs) {
            Long until = hostCooldownUntilMs.get(host);
            if (until != null
                    && SystemClock.elapsedRealtime() < until) {
                throw new Exception("source cooling down: " + host);
            }
        }
    }

    private static void noteRateLimited(String host,
                                        HttpURLConnection conn) {
        long delayMs = 60000L;
        try {
            String ra = conn.getHeaderField("Retry-After");
            if (ra != null) {
                long sec = Long.parseLong(ra.trim());
                if (sec > 0) delayMs = sec * 1000L;
            }
        } catch (Exception ignored) {
        }
        delayMs = Math.min(delayMs, 10L * 60L * 1000L);
        delayMs += (long) (delayMs * 0.1 * Math.random());
        synchronized (hostCooldownUntilMs) {
            hostCooldownUntilMs.put(host,
                    SystemClock.elapsedRealtime() + delayMs);
        }
    }

    private static FetchResult fetch(String urlStr, int timeoutMs,
                                     ConnBag bag)
            throws Exception {
        checkHostCooldown(new URL(urlStr).getHost());
        HttpURLConnection conn = (HttpURLConnection)
                new URL(urlStr).openConnection();
        if (bag != null) bag.add(conn);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", userAgent());
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        FetchResult fr = new FetchResult();
        try {
            fr.status = conn.getResponseCode();
            if (fr.status == 429) {
                noteRateLimited(conn.getURL().getHost(), conn);
            }
            fr.finalUrl = conn.getURL().toString();
            InputStream in = fr.status >= 400
                    ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(in, "UTF-8"));
                char[] buf = new char[8192];
                int n;
                while ((n = br.read(buf)) > 0 && sb.length() < 300000) {
                    sb.append(buf, 0, n);
                }
                br.close();
            }
            fr.body = sb.toString();
        } finally {
            if (bag != null) bag.remove(conn);
            conn.disconnect();
        }
        return fr;
    }

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 保存结论与历史,供无障碍服务/主界面读取;返回保存前的旧状态。 */
    public static int saveResult(Context ctx, Result r) {
        // v20 全量结论更新轻量探测基线(仅完整出口结论)
        if (r.ipOk && r.countryCode.length() == 2) {
            baselineIp = r.ip;
            baselineCode = r.countryCode.toUpperCase(Locale.US);
            lastFullCheckMs = r.checkedAt > 0 ? r.checkedAt
                    : System.currentTimeMillis();
        }
        SharedPreferences p = prefs(ctx);
        int old = p.getInt(KEY_STATE, STATE_YELLOW);
        long now = r.checkedAt > 0 ? r.checkedAt : System.currentTimeMillis();

        // 历史:最近 20 条,30 秒内同状态同 IP 去重
        String history = p.getString(KEY_HISTORY, "");
        String entry = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date(now))
                + "|" + r.state
                + "|" + (r.country.length() > 0 ? r.country : "未知")
                + "|" + maskIp(r.ip)
                + "|" + r.notesText()
                + "|" + r.countryCode.toUpperCase(Locale.US)
                + "|" + now
                + "|" + r.asn
                + "|" + r.connType
                + "|" + r.networkOperator.replace("|", " ");
        List<String> lines = new ArrayList<String>();
        if (history != null && history.length() > 0) {
            for (String line : history.split("\n")) {
                if (line.length() > 0) lines.add(line);
            }
        }
        boolean dup = false;
        if (!lines.isEmpty()) {
            String[] last = lines.get(0).split("\\|", -1);
            String[] cur = entry.split("\\|", -1);
            // 同分钟同状态同脱敏 IP 视为重复
            if (last.length >= 4 && cur.length >= 4
                    && last[0].substring(0, Math.min(11, last[0].length()))
                            .equals(cur[0].substring(0,
                                    Math.min(11, cur[0].length())))
                    && last[1].equals(cur[1]) && last[3].equals(cur[3])) {
                dup = true;
            }
        }
        if (!dup) lines.add(0, entry);
        while (lines.size() > HISTORY_MAX) lines.remove(lines.size() - 1);
        StringBuilder hb = new StringBuilder();
        for (String line : lines) {
            if (hb.length() > 0) hb.append("\n");
            hb.append(line);
        }

        p.edit()
                .putInt(KEY_STATE, r.state)
                .putString(KEY_STATE_TEXT, r.residentText())
                .putString(KEY_COUNTRY, r.country)
                .putString(KEY_COUNTRY_CODE,
                        r.countryCode.toUpperCase(Locale.US))
                .putLong(KEY_LAST_CHECK, now)
                .putBoolean(KEY_HAS_STATE, true)
                .putString(KEY_HISTORY, hb.toString())
                .putString(KEY_ASN, r.asn.length() > 0 ? r.asn
                        : p.getString(KEY_ASN, ""))
                .putBoolean(KEY_LOCK_DEV, r.lockDeviation)
                .putBoolean(KEY_ASN_LOCK_DEV, r.asnLockDeviation)
                .putBoolean(KEY_VPN_DOWN, r.vpnDown)
                .putBoolean(KEY_VPN_BASELINE,
                        r.vpnBaselineSeen)
                .putString(KEY_CONN_TYPE, r.connType.length() > 0
                        ? r.connType
                        : p.getString(KEY_CONN_TYPE, ""))
                .putString(KEY_IPV6_ADDR, r.ipv6.length() > 0
                        ? r.ipv6 : p.getString(KEY_IPV6_ADDR, ""))
                .putString(KEY_IPV6_PREFIX, r.ipv6Prefix.length() > 0
                        ? r.ipv6Prefix
                        : p.getString(KEY_IPV6_PREFIX, ""))
                .apply();
        return old;
    }

    public static String maskIp(String ip) {
        if (ip == null || ip.length() == 0) return "未知";
        if (ip.contains(":")) {
            String[] parts = ip.split(":");
            String head = parts.length >= 2
                    ? parts[0] + ":" + parts[1] : parts[0];
            return head + ":*::*";
        }
        String[] parts = ip.split("\\.");
        if (parts.length == 4) return parts[0] + "." + parts[1] + ".*.*";
        return ip;
    }

    public static int currentState(Context ctx) {
        return prefs(ctx).getInt(KEY_STATE, STATE_YELLOW);
    }

    public static boolean isStale(Context ctx) {
        long last = prefs(ctx).getLong(KEY_LAST_CHECK, 0);
        return last == 0 || System.currentTimeMillis() - last > FRESH_MS;
    }

    /** 有效状态:过期默认按黄色(fail-closed);软过期超 30 分钟且
     *  上次结论绿时放行(用户二次确认开启,风险自担)。 */
    public static int effectiveState(Context ctx) {
        if (isStale(ctx)) {
            if (isSoftStaleRelease(ctx)) return STATE_GREEN;
            return STATE_YELLOW;
        }
        return currentState(ctx);
    }

    public static boolean softStale(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SOFT_STALE, false);
    }

    public static void setSoftStale(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_SOFT_STALE, on).apply();
    }

    /** 软过期放行条件:已开启、上次绿、过期超过 30 分钟仍无新结果。 */
    public static boolean isSoftStaleRelease(Context ctx) {
        if (!softStale(ctx)) return false;
        if (currentState(ctx) != STATE_GREEN) return false;
        long last = prefs(ctx).getLong(KEY_LAST_CHECK, 0);
        return last > 0
                && System.currentTimeMillis() - last
                        > SOFT_STALE_RELEASE_MS;
    }

    // ---- v8 差旅模式(24 小时,到期自动关闭) ----
    public static boolean travelMode(Context ctx) {
        long until = prefs(ctx).getLong(KEY_TRAVEL_UNTIL, 0);
        if (until <= 0) return false;
        if (System.currentTimeMillis() > until) {
            prefs(ctx).edit().putLong(KEY_TRAVEL_UNTIL, 0).apply();
            addHistoryEvent(ctx, "差旅模式到期自动关闭");
            if (!NetAccess.monitorOnly(ctx)) Notifications.info(ctx, "差旅模式已到期关闭",
                    "国家锁定与环境警告恢复正常拦截/提示。");
            return false;
        }
        return true;
    }

    public static long travelUntil(Context ctx) {
        return travelMode(ctx)
                ? prefs(ctx).getLong(KEY_TRAVEL_UNTIL, 0) : 0;
    }

    public static void setTravelMode(Context ctx, boolean on) {
        prefs(ctx).edit().putLong(KEY_TRAVEL_UNTIL,
                on ? System.currentTimeMillis() + 24L * 3600 * 1000 : 0)
                .apply();
        addHistoryEvent(ctx, on ? "差旅模式开启(24 小时)"
                : "差旅模式手动关闭");
    }

    /** 把事件写入检测历史(差旅开关等)。 */
    public static void addHistoryEvent(Context ctx, String text) {
        SharedPreferences p = prefs(ctx);
        long now = System.currentTimeMillis();
        String entry = new SimpleDateFormat("MM-dd HH:mm:ss",
                Locale.CHINA).format(new Date(now))
                + "|" + currentState(ctx) + "|事件|-|"
                + text.replace("|", " ").replace("\n", " ")
                + "|" + p.getString(KEY_COUNTRY_CODE, "")
                + "|" + now + "|" + p.getString(KEY_ASN, "") + "||";
        String history = p.getString(KEY_HISTORY, "");
        StringBuilder hb = new StringBuilder(entry);
        int count = 1;
        if (history != null && history.length() > 0) {
            for (String line : history.split("\n")) {
                if (count >= HISTORY_MAX) break;
                if (line.length() > 0) {
                    hb.append("\n").append(line);
                    count++;
                }
            }
        }
        p.edit().putString(KEY_HISTORY, hb.toString()).apply();
    }

    // ---- v8 拦截记录(原因可观测 + 误报标记) ----
    public static void recordBlock(Context ctx, String trigger,
                                   String pkg) {
        SharedPreferences p = prefs(ctx);
        long now = System.currentTimeMillis();
        String entry = now + "|"
                + trigger.replace("|", " ").replace("\n", " ")
                + "|" + p.getString(KEY_COUNTRY_CODE, "")
                + "|" + p.getString(KEY_ASN, "")
                + "|" + (pkg != null ? pkg : "") + "|0";
        String log = p.getString(KEY_BLOCK_LOG, "");
        StringBuilder sb = new StringBuilder(entry);
        int count = 1;
        if (log != null && log.length() > 0) {
            for (String line : log.split("\n")) {
                if (count >= 100) break;
                if (line.length() > 0) {
                    sb.append("\n").append(line);
                    count++;
                }
            }
        }
        p.edit().putString(KEY_BLOCK_LOG, sb.toString()).apply();
    }

    /** 拦截记录行(新→旧):epoch|触发项|国家|ASN|包名|误报0/1 */
    public static List<String[]> blockLog(Context ctx) {
        List<String[]> out = new ArrayList<String[]>();
        String log = prefs(ctx).getString(KEY_BLOCK_LOG, "");
        if (log != null && log.length() > 0) {
            for (String line : log.split("\n")) {
                String[] f = line.split("\\|", -1);
                if (f.length >= 6) out.add(f);
            }
        }
        return out;
    }

    public static void markBlockFalsePositive(Context ctx, int index) {
        List<String[]> rows = blockLog(ctx);
        if (index < 0 || index >= rows.size()) return;
        rows.get(index)[5] = "1";
        StringBuilder sb = new StringBuilder();
        for (String[] f : rows) {
            if (sb.length() > 0) sb.append("\n");
            for (int i = 0; i < f.length; i++) {
                if (i > 0) sb.append("|");
                sb.append(f[i]);
            }
        }
        prefs(ctx).edit().putString(KEY_BLOCK_LOG, sb.toString()).apply();
    }

    public static String blockLogText(Context ctx) {
        List<String[]> rows = blockLog(ctx);
        if (rows.isEmpty()) return "暂无拦截记录";
        StringBuilder sb = new StringBuilder();
        for (String[] f : rows) {
            long ts = 0;
            try { ts = Long.parseLong(f[0]); } catch (Exception ignored) {}
            sb.append(new SimpleDateFormat("MM-dd HH:mm:ss",
                    Locale.CHINA).format(new Date(ts)))
                    .append(" ").append(f[1])
                    .append(" 国家:").append(f[2].length() > 0 ? f[2] : "未知")
                    .append(" ASN:").append(f[3].length() > 0 ? f[3] : "未知")
                    .append(" 应用:").append(f[4])
                    .append("1".equals(f[5]) ? " [误报]" : "")
                    .append("\n");
        }
        return sb.toString().trim();
    }

    /** 多目标集合;首次调用时把 v2 单目标迁移进来。 */
    public static Set<String> getTargets(Context ctx) {
        SharedPreferences p = prefs(ctx);
        Set<String> set = p.getStringSet(KEY_TARGETS, null);
        if (set == null) {
            set = new HashSet<String>();
            String old = p.getString(KEY_TARGET_PKG, "");
            if (old != null && old.length() > 0) set.add(old);
            p.edit().putStringSet(KEY_TARGETS, new HashSet<String>(set))
                    .apply();
        }
        return new HashSet<String>(set);
    }

    public static void setTargets(Context ctx, Set<String> targets) {
        prefs(ctx).edit()
                .putStringSet(KEY_TARGETS, new HashSet<String>(targets))
                .apply();
    }

    public static String historyText(Context ctx) {
        String history = prefs(ctx).getString(KEY_HISTORY, "");
        if (history == null || history.length() == 0) return "暂无检测记录";
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String line : history.split("\n")) {
            if (shown >= 20) break;
            shown++;
            String[] f = line.split("\\|", -1);
            if (f.length < 4) continue;
            int st;
            try { st = Integer.parseInt(f[1]); }
            catch (Exception e) { st = STATE_YELLOW; }
            String dot = st == STATE_GREEN ? "🟢"
                    : st == STATE_RED ? "🔴" : "🟡";
            sb.append(f[0]).append(" ").append(dot).append(" ")
                    .append(f[2]).append(" ").append(f[3]);
            if (f.length >= 5 && f[4].length() > 0) {
                sb.append(" · ").append(f[4]);
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }
}
