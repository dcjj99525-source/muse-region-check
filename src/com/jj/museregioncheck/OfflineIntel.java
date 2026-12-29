package com.jj.museregioncheck;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * v19 离线 IP 情报:OpenASN ASN 分类(CC0 数据,MIT 代码仓库)+
 * Tor Project 官方 Bulk Exit List。
 *
 * 设计:APK 内嵌种子数据保证首次可用;后台定期更新到 filesDir,
 * 下载失败/校验不过保留旧表,绝不因更新失败清空(fail-closed)。
 * 查询全本地:出口 IP 不发给 OpenASN/Tor(下载名单本身不带查询参数,
 * 对方只能看到下载请求的源 IP,与其他检测请求相同)。
 *
 * OpenASN asn-categories 是 ASN 级分类,不是 IP 段级:
 * category=isp/hosting/business/education_research/government_admin,
 * flags=vpn_provider/mobile_carrier/bad_asn/cdn/hosting_extra/
 * enterprise_gw。relay/Tor 覆盖层不在该表内,Tor 用官方名单补。
 * residential_isp 只是"未见基础设施信号",不是住宅证明。
 */
public final class OfflineIntel {

    // code 低 3 位 category
    public static final int CAT_UNKNOWN = 0;
    public static final int CAT_ISP = 1;
    public static final int CAT_HOSTING = 2;
    public static final int CAT_BUSINESS = 3;
    public static final int CAT_EDUCATION = 4;
    public static final int CAT_GOVERNMENT = 5;
    // flags
    public static final int FLAG_VPN = 8;
    public static final int FLAG_MOBILE = 16;
    public static final int FLAG_BAD = 32;
    public static final int FLAG_CDN = 64;
    public static final int FLAG_HOSTING_EXTRA = 128;
    public static final int FLAG_ENTERPRISE_GW = 256;

    private static final String ASN_ASSET = "openasn_asn.bin";
    private static final String TOR_ASSET = "tor_exits.txt";
    private static final String ASN_FILE = "openasn_asn.bin";
    private static final String TOR_FILE = "tor_exits.txt";
    private static final String ASN_URL =
            "https://github.com/openasn/openasn/releases/download/"
            + "latest/asn-categories.csv";
    private static final String TOR_URL =
            "https://check.torproject.org/torbulkexitlist";
    private static final long ASN_UPDATE_MS = 7L * 24 * 3600 * 1000;
    private static final long TOR_UPDATE_MS = 6L * 3600 * 1000;
    private static final String KEY_ASN_UPDATED = "intel_asn_updated_ms";
    private static final String KEY_TOR_UPDATED = "intel_tor_updated_ms";
    // v20 更新失败冷却:失败后 1 小时内不重试,弱网不反复拉大文件
    private static final String KEY_ASN_FAIL = "intel_asn_fail_ms";
    private static final String KEY_TOR_FAIL = "intel_tor_fail_ms";
    private static final long FAIL_COOLDOWN_MS = 3600L * 1000L;
    private static final java.util.concurrent.ExecutorService UPDATE_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r,
                                    "offline-intel-update");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    private static volatile Map<Long, Integer> asnMap;
    private static volatile Set<String> torSet;
    private static volatile boolean updating = false;

    private OfflineIntel() {}

    public static String categoryName(int code) {
        if ((code & FLAG_VPN) != 0) return "VPN 服务商网络";
        if ((code & FLAG_MOBILE) != 0) return "移动运营商";
        switch (code & 7) {
            case CAT_ISP: return "ISP/住宅类";
            case CAT_HOSTING: return "托管/数据中心";
            case CAT_BUSINESS: return "企业网络";
            case CAT_EDUCATION: return "教育科研";
            case CAT_GOVERNMENT: return "政府机构";
            default: return "未知";
        }
    }

    /** 高风险基础设施:hosting/vpn/bad/cdn/hosting_extra。 */
    public static boolean isRisky(int code) {
        return (code & 7) == CAT_HOSTING
                || (code & (FLAG_VPN | FLAG_BAD | FLAG_CDN
                        | FLAG_HOSTING_EXTRA)) != 0;
    }

    /** 放行信号:ISP 或移动运营商且无风险标记。 */
    public static boolean isAccess(int code) {
        return !isRisky(code)
                && ((code & 7) == CAT_ISP
                        || (code & FLAG_MOBILE) != 0);
    }

    /** 查 ASN 分类 code;无数据返回 -1(调用方按未知处理)。 */
    public static int lookupAsn(Context ctx, long asn) {
        Map<Long, Integer> m = asnMap(ctx);
        if (m == null || asn <= 0) return -1;
        Integer c = m.get(asn);
        return c == null ? -1 : c;
    }

    public static boolean isTorExit(Context ctx, String ip) {
        if (ip == null || ip.length() == 0 || ip.contains(":")) {
            return false; // 官方 bulk 名单仅 IPv4
        }
        Set<String> s = torSet(ctx);
        return s != null && s.contains(ip.trim());
    }

    public static boolean hasData(Context ctx) {
        return asnMap(ctx) != null && torSet(ctx) != null;
    }

    public static String statusText(Context ctx) {
        SharedPreferences p = RegionChecker.prefs(ctx);
        long asnMs = p.getLong(KEY_ASN_UPDATED, 0);
        long torMs = p.getLong(KEY_TOR_UPDATED, 0);
        Map<Long, Integer> m = asnMap(ctx);
        Set<String> t = torSet(ctx);
        return "OpenASN " + (m == null ? "无数据"
                        : m.size() + " 个 ASN")
                + (asnMs > 0 ? "(已更新)" : "(内嵌种子)")
                + " · Tor 出口 " + (t == null ? "无数据"
                        : t.size() + " 个")
                + (torMs > 0 ? "(已更新)" : "(内嵌种子)");
    }

    private static Map<Long, Integer> asnMap(Context ctx) {
        Map<Long, Integer> m = asnMap;
        if (m != null) return m;
        synchronized (OfflineIntel.class) {
            if (asnMap != null) return asnMap;
            byte[] data = readCacheOrAsset(ctx, ASN_FILE, ASN_ASSET);
            asnMap = parseBin(data);
            return asnMap;
        }
    }

    private static Set<String> torSet(Context ctx) {
        Set<String> s = torSet;
        if (s != null) return s;
        synchronized (OfflineIntel.class) {
            if (torSet != null) return torSet;
            byte[] data = readCacheOrAsset(ctx, TOR_FILE, TOR_ASSET);
            torSet = parseTor(data);
            return torSet;
        }
    }

    private static byte[] readCacheOrAsset(Context ctx, String file,
                                           String asset) {
        try {
            File f = new File(ctx.getFilesDir(), file);
            if (f.isFile() && f.length() > 0) {
                byte[] b = readAll(new FileInputStream(f));
                if (b != null && b.length > 0) return b;
            }
        } catch (Exception ignored) {
        }
        try {
            return readAll(ctx.getAssets().open(asset));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    static Map<Long, Integer> parseBin(byte[] data) {
        if (data == null || data.length < 9) return null;
        if (data[0] != 'O' || data[1] != 'A' || data[2] != 'S'
                || data[3] != 'N' || data[4] != '1') return null;
        long count = ((data[5] & 0xffL) << 24)
                | ((data[6] & 0xffL) << 16)
                | ((data[7] & 0xffL) << 8) | (data[8] & 0xffL);
        if (count < 1000 || count > 2000000) return null;
        Map<Long, Integer> m = new HashMap<Long, Integer>(
                (int) (count * 1.4));
        int pos = 9;
        long asn = 0;
        for (long i = 0; i < count; i++) {
            long delta = 0;
            int shift = 0;
            while (true) {
                if (pos >= data.length) return null;
                int b = data[pos++] & 0xff;
                delta |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
                if (shift > 35) return null;
            }
            asn += delta;
            if (pos + 2 > data.length) return null;
            int code = ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
            pos += 2;
            m.put(asn, code);
        }
        return m;
    }

    static Set<String> parseTor(byte[] data) {
        if (data == null || data.length == 0) return null;
        Set<String> s = new HashSet<String>();
        String text = new String(data, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            String ip = line.trim();
            if (isIpv4(ip)) s.add(ip);
        }
        return s.size() >= 100 ? s : null;
    }

    static boolean isIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.length() == 0 || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) return false;
            }
            try {
                if (Integer.parseInt(part) > 255) return false;
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /** 后台更新过期数据;不阻塞当前检测,失败保留旧表。 */
    public static void maybeUpdate(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        SharedPreferences p = RegionChecker.prefs(app);
        long now = System.currentTimeMillis();
        final boolean asnDue = now - p.getLong(KEY_ASN_UPDATED, 0)
                >= ASN_UPDATE_MS
                && now - p.getLong(KEY_ASN_FAIL, 0)
                        >= FAIL_COOLDOWN_MS;
        final boolean torDue = now - p.getLong(KEY_TOR_UPDATED, 0)
                >= TOR_UPDATE_MS
                && now - p.getLong(KEY_TOR_FAIL, 0)
                        >= FAIL_COOLDOWN_MS;
        if ((!asnDue && !torDue) || updating) return;
        updating = true;
        UPDATE_POOL.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (torDue) updateTor(app);
                    if (asnDue) updateAsn(app);
                } finally {
                    updating = false;
                }
            }
        });
    }

    private static void updateTor(Context app) {
        try {
            byte[] data = download(TOR_URL, 512 * 1024);
            Set<String> parsed = parseTor(data);
            if (parsed == null) {
                markFail(app, KEY_TOR_FAIL);
                return;
            }
            writeAtomic(app, TOR_FILE, data);
            synchronized (OfflineIntel.class) { torSet = parsed; }
            RegionChecker.prefs(app).edit()
                    .putLong(KEY_TOR_UPDATED,
                            System.currentTimeMillis())
                    .putLong(KEY_TOR_FAIL, 0).apply();
        } catch (Exception ignored) {
            markFail(app, KEY_TOR_FAIL); // 保留旧表+失败冷却
        }
    }

    private static void markFail(Context app, String key) {
        RegionChecker.prefs(app).edit()
                .putLong(key, System.currentTimeMillis()).apply();
    }

    private static void updateAsn(Context app) {
        try {
            byte[] csv = download(ASN_URL, 16 * 1024 * 1024);
            byte[] bin = distillCsv(csv);
            Map<Long, Integer> parsed = parseBin(bin);
            if (parsed == null || parsed.size() < 50000) {
                markFail(app, KEY_ASN_FAIL);
                return;
            }
            writeAtomic(app, ASN_FILE, bin);
            synchronized (OfflineIntel.class) { asnMap = parsed; }
            RegionChecker.prefs(app).edit()
                    .putLong(KEY_ASN_UPDATED,
                            System.currentTimeMillis())
                    .putLong(KEY_ASN_FAIL, 0).apply();
        } catch (Exception ignored) {
            markFail(app, KEY_ASN_FAIL); // 保留旧表+失败冷却
        }
    }

    /** CSV -> 与种子相同的精简二进制(与 tools/make_offline_intel.py 一致)。 */
    static byte[] distillCsv(byte[] csv) throws Exception {
        BufferedReader br = new BufferedReader(
                new InputStreamReader(
                        new java.io.ByteArrayInputStream(csv),
                        StandardCharsets.UTF_8));
        String header = br.readLine();
        if (header == null || !header.startsWith("asn,")) return null;
        java.util.TreeMap<Long, Integer> rows =
                new java.util.TreeMap<Long, Integer>();
        String line;
        while ((line = br.readLine()) != null) {
            // asn,org,country,category,network_role,flags
            // org 可能含逗号被引号包裹:从尾部取最后 4 个字段更稳妥
            String[] tail = splitTail(line);
            if (tail == null) continue;
            long asn;
            try { asn = Long.parseLong(tail[0].trim()); }
            catch (Exception e) { continue; }
            int code = categoryCode(tail[1].trim());
            for (String f : tail[3].split("\\|")) {
                code |= flagCode(f.trim().replace("\"", ""));
            }
            rows.put(asn, code);
        }
        if (rows.size() < 50000) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'O', 'A', 'S', 'N', '1'});
        int count = rows.size();
        out.write((count >>> 24) & 0xff);
        out.write((count >>> 16) & 0xff);
        out.write((count >>> 8) & 0xff);
        out.write(count & 0xff);
        long prev = 0;
        for (Map.Entry<Long, Integer> e : rows.entrySet()) {
            long delta = e.getKey() - prev;
            prev = e.getKey();
            while (true) {
                int b = (int) (delta & 0x7f);
                delta >>>= 7;
                if (delta != 0) out.write(b | 0x80);
                else { out.write(b); break; }
            }
            int code = e.getValue();
            out.write((code >>> 8) & 0xff);
            out.write(code & 0xff);
        }
        return out.toByteArray();
    }

    /** 返回 [asn, category, network_role, flags];解析失败 null。 */
    private static String[] splitTail(String line) {
        int first = line.indexOf(',');
        if (first <= 0) return null;
        String asn = line.substring(0, first);
        // 尾部三字段 category,network_role,flags 不含逗号
        int c3 = line.lastIndexOf(',');
        int c2 = c3 > 0 ? line.lastIndexOf(',', c3 - 1) : -1;
        int c1 = c2 > 0 ? line.lastIndexOf(',', c2 - 1) : -1;
        if (c1 <= first) return null;
        return new String[]{asn,
                line.substring(c1 + 1, c2),
                line.substring(c2 + 1, c3),
                line.substring(c3 + 1)};
    }

    private static int categoryCode(String cat) {
        if ("isp".equals(cat)) return CAT_ISP;
        if ("hosting".equals(cat)) return CAT_HOSTING;
        if ("business".equals(cat)) return CAT_BUSINESS;
        if ("education_research".equals(cat)) return CAT_EDUCATION;
        if ("government_admin".equals(cat)) return CAT_GOVERNMENT;
        return CAT_UNKNOWN;
    }

    private static int flagCode(String flag) {
        if ("vpn_provider".equals(flag)) return FLAG_VPN;
        if ("mobile_carrier".equals(flag)) return FLAG_MOBILE;
        if ("bad_asn".equals(flag)) return FLAG_BAD;
        if ("cdn".equals(flag)) return FLAG_CDN;
        if ("hosting_extra".equals(flag)) return FLAG_HOSTING_EXTRA;
        if ("enterprise_gw".equals(flag)) return FLAG_ENTERPRISE_GW;
        return 0;
    }

    private static byte[] download(String url, int maxBytes)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent",
                "MuseRegionCheck offline-intel");
        int status = conn.getResponseCode();
        if (status < 200 || status >= 300) {
            conn.disconnect();
            return null;
        }
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > maxBytes) {
                in.close();
                conn.disconnect();
                return null;
            }
        }
        in.close();
        conn.disconnect();
        return out.toByteArray();
    }

    private static void writeAtomic(Context app, String name,
                                    byte[] data) throws Exception {
        File tmp = new File(app.getFilesDir(), name + ".tmp");
        FileOutputStream fos = new FileOutputStream(tmp);
        fos.write(data);
        fos.close();
        File dst = new File(app.getFilesDir(), name);
        if (!tmp.renameTo(dst)) {
            // 覆盖失败时直接写目标,避免丢数据
            FileOutputStream direct = new FileOutputStream(dst);
            direct.write(data);
            direct.close();
            tmp.delete();
        }
    }
}
