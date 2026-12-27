package audio.player;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * OnlineMusic — 聆境「在线搜歌」工具类。
 *
 * 数据源（均为公开开放接口，不含任何绕过付费/版权限制的能力）：
 *   ① iTunes Search API  —— 搜索曲目/歌手/专辑，返回封面 + 30 秒试听流（previewUrl，官方开放）；
 *   ② lrclib.net         —— 开放歌词库，按「歌名 + 歌手 + 时长」匹配 LRC 歌词。
 *
 * 下载：仅把 iTunes 官方试听片段 / 封面 / 歌词 缓存到本地 downloads 目录，便于离线回放与收藏。
 * 完整的正版音频文件需用户自己拥有合法来源，本类不提供任何抓取付费曲目的能力。
 */
public class OnlineMusic {

    /** 一首在线搜索结果（试听） */
    public static class Hit {
        public String title;
        public String artist;
        public String album;
        public String previewUrl;   /* 30 秒试听流（官方开放） */
        public String artworkUrl;   /* 封面大图 */
        public long durationMs;     /* 时长（iTunes 返回毫秒） */

        public String display() {
            String a = artist == null || artist.isEmpty() ? "" : artist + " - ";
            return a + (title == null || title.isEmpty() ? "未知" : title);
        }
    }

    /** 一次歌词匹配结果 */
    public static class LyricResult {
        public boolean found;
        public String lrc;          /* 同步歌词（时间轴），未找到则为 null */
        public String plain;        /* 纯文本歌词，未找到则为 null */
    }

    /* ---- 网络超时 ---- */
    private static final int CONNECT_TIMEOUT = 8000;
    private static final int READ_TIMEOUT = 12000;

    private OnlineMusic() {}

    /* ==================== ① iTunes 搜索 ==================== */

    /**
     * 搜索 iTunes（默认 30 条，按流行度排序）。
     * @param query  关键词（歌名/歌手/专辑）
     * @param limit  返回条数上限
     */
    public static List<Hit> search(String query, int limit) throws Exception {
        List<Hit> out = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return out;
        String q = URLEncoder.encode(query.trim(), "UTF-8");
        /* 地区回退：默认 us 搜不到中文曲目，优先 tw（繁体中文曲库最全），再退 hk。
         * 逐个尝试，取首个有结果的地区，保证中文/英文都能搜到。 */
        String[] countries = {"tw", "hk", "us"};
        JsonObject root = null;
        String json = null;
        for (String c : countries) {
            String url = "https://itunes.apple.com/search?term=" + q
                    + "&media=music&entity=song&country=" + c
                    + "&limit=" + Math.max(1, Math.min(limit, 50));
            json = httpGet(url);
            root = new JsonParser().parse(json).getAsJsonObject();
            if (root.get("resultCount") != null && root.get("resultCount").getAsInt() > 0) break;
        }
        if (root == null || root.get("resultCount") == null || root.get("resultCount").getAsInt() == 0) return out;
        JsonArray arr = root.getAsJsonArray("results");
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            Hit h = new Hit();
            h.title = str(o, "trackName");
            h.artist = str(o, "artistName");
            h.album = str(o, "collectionName");
            h.previewUrl = str(o, "previewUrl");
            h.artworkUrl = str(o, "artworkUrl100");
            /* 封面换高清：100x100 → 600x600 */
            if (h.artworkUrl != null && h.artworkUrl.contains("100x100")) {
                h.artworkUrl = h.artworkUrl.replace("100x100", "600x600");
            }
            h.durationMs = longOf(o, "trackTimeMillis");
            /* 跳过没有试听流的条目（无 previewUrl 无法在线播放） */
            if (h.previewUrl != null && !h.previewUrl.isEmpty()) out.add(h);
        }
        return out;
    }

    /** 搜索（默认 30 条） */
    public static List<Hit> search(String query) throws Exception {
        return search(query, 30);
    }

    /* ==================== ② 歌词匹配（lrclib） ==================== */

    /**
     * 按歌名+歌手+时长匹配同步歌词（LRC）。
     * @param title      歌名
     * @param artist     歌手
     * @param durationMs 时长（毫秒，可 0=未知）
     */
    public static LyricResult fetchLyric(String title, String artist, long durationMs) {
        LyricResult r = new LyricResult();
        try {
            StringBuilder u = new StringBuilder("https://lrclib.net/api/search?");
            u.append("track_name=").append(URLEncoder.encode(nvl(title), "UTF-8"));
            u.append("&artist_name=").append(URLEncoder.encode(nvl(artist), "UTF-8"));
            if (durationMs > 0) u.append("&duration=").append(durationMs / 1000);
            String json = httpGet(u.toString());
            JsonArray arr = new JsonParser().parse(json).getAsJsonArray();
            if (arr.size() == 0) return r;
            JsonObject o = arr.get(0).getAsJsonObject();
            String synced = str(o, "syncedLyrics");
            String plain = str(o, "plainLyrics");
            if (synced != null && !synced.isEmpty()) {
                r.found = true;
                r.lrc = synced;
                r.plain = plain;
            } else if (plain != null && !plain.isEmpty()) {
                r.found = true;
                r.plain = plain;
            }
        } catch (Exception ignored) {
            /* 网络/解析失败均视为未找到，静默降级 */
        }
        return r;
    }

    /* ==================== ③ 下载到本地 downloads 目录 ==================== */

    /**
     * 把 URL 下载到本地文件（试听流/封面均可）。
     * @param url        源地址
     * @param targetDir  目标目录
     * @param fileName   目标文件名（不含路径）
     * @return 成功返回文件，失败返回 null
     */
    public static File download(String url, File targetDir, String fileName) {
        if (url == null || url.isEmpty()) return null;
        if (targetDir != null && !targetDir.exists()) targetDir.mkdirs();
        File out = new File(targetDir, sanitize(fileName));
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (EchoRealm OnlineMusic)");
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            return out.exists() && out.length() > 0 ? out : null;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /* ==================== 内部工具 ==================== */

    private static String httpGet(String urlStr) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (EchoRealm OnlineMusic)");
            conn.setRequestProperty("Accept", "application/json");
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private static String str(JsonObject o, String key) {
        if (o.get(key) == null || o.get(key).isJsonNull()) return null;
        return o.get(key).getAsString();
    }

    private static long longOf(JsonObject o, String key) {
        if (o.get(key) == null || o.get(key).isJsonNull()) return 0;
        try { return o.get(key).getAsLong(); } catch (Exception e) { return 0; }
    }

    private static String nvl(String s) { return s == null ? "" : s; }

    /** 文件名清洗：去掉 Windows 非法字符与路径分隔符 */
    private static String sanitize(String s) {
        if (s == null) return "download";
        String out = s.replaceAll("[\\\\/:*?\"<>|]", "_").replaceAll("\\s+", " ").trim();
        return out.isEmpty() ? "download" : out;
    }
}
