package audio.player;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * MusicPlayerDB — 聆境的 MySQL 接入工具类。
 *
 * 设计原则：连接失败自动降级。数据库连不上时播放器照常工作，
 * 只损失"播放历史 / 收藏入库"这类附加能力。
 *
 * 配置：与 config.properties 同目录的 db.properties（不存在则用默认值）：
 *   db.host / db.port / db.user / db.password / db.name
 *
 * 用法（手动初始化 / 验证）：
 *   java -cp classes;lib\mysql-connector-j-8.0.33.jar audio.player.MusicPlayerDB init
 *     —— 初始化（建库建表 + 导入 playlist.json）+ 打印统计
 */
public class MusicPlayerDB {

    /** 数据库是否已成功启用（供播放器查询） */
    public static volatile boolean ENABLED = false;

    private static String DB_HOST = "localhost";
    private static int    DB_PORT = 3306;
    private static String DB_USER = "root";
    private static String DB_PASS = "";
    private static String DB_NAME = "musicplayer";

    static {
        Properties p = new Properties();
        File f = new File(System.getProperty("user.dir"), "db.properties");
        if (!f.exists()) f = new File("db.properties");
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
                DB_HOST = p.getProperty("db.host", DB_HOST);
                DB_PORT = parseInt(p.getProperty("db.port"), DB_PORT);
                DB_USER = p.getProperty("db.user", DB_USER);
                DB_PASS = p.getProperty("db.password", DB_PASS);
                DB_NAME = p.getProperty("db.name", DB_NAME);
            } catch (Exception ignored) {}
        }
        /* 环境变量优先于配置文件，避免密码明文随源码分享 */
        String envUser = System.getenv("MUSICPLAYER_DB_USER");
        if (envUser != null && !envUser.trim().isEmpty()) DB_USER = envUser.trim();
        String envPass = System.getenv("MUSICPLAYER_DB_PASSWORD");
        if (envPass != null && !envPass.isEmpty()) DB_PASS = envPass;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static String url() {
        return "jdbc:mysql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME
                + "?useSSL=false&allowPublicKeyRetrieval=true"
                + "&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&createDatabaseIfNotExist=true";
    }

    private static Connection connect() throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");
        return DriverManager.getConnection(url(), DB_USER, DB_PASS);
    }

    /** 幂等初始化：确保库表存在；歌曲表为空时导入 playlist.json。任何失败都静默降级。 */
    public static void init() {
        try (Connection c = connect()) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS songs ("
                        + "  id INT UNSIGNED AUTO_INCREMENT PRIMARY KEY,"
                        + "  path VARCHAR(1000) NOT NULL,"
                        + "  title VARCHAR(255) NOT NULL DEFAULT '',"
                        + "  artist VARCHAR(255) NOT NULL DEFAULT '',"
                        + "  album VARCHAR(255) NOT NULL DEFAULT '',"
                        + "  duration DOUBLE NOT NULL DEFAULT 0,"
                        + "  format VARCHAR(10) NOT NULL DEFAULT '',"
                        + "  size_bytes BIGINT NOT NULL DEFAULT 0,"
                        + "  play_count INT UNSIGNED NOT NULL DEFAULT 0,"
                        + "  last_played DATETIME NULL,"
                        + "  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                        + "  UNIQUE KEY uk_path (path(255)),"
                        + "  KEY idx_title (title), KEY idx_artist (artist)) ENGINE=InnoDB");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS play_history ("
                        + "  id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,"
                        + "  song_id INT UNSIGNED NOT NULL,"
                        + "  started_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                        + "  played_to DOUBLE NOT NULL DEFAULT 0,"
                        + "  KEY idx_song (song_id), KEY idx_started (started_at)) ENGINE=InnoDB");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS favorites ("
                        + "  id INT UNSIGNED AUTO_INCREMENT PRIMARY KEY,"
                        + "  song_id INT UNSIGNED NOT NULL,"
                        + "  list_name VARCHAR(50) NOT NULL DEFAULT '默认歌单',"
                        + "  added_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                        + "  UNIQUE KEY uk_fav (song_id, list_name)) ENGINE=InnoDB");
            }
            importPlaylist(c);
            ENABLED = true;
        } catch (Throwable t) {
            ENABLED = false;
        }
    }

    /** 歌曲表为空时，把 playlist.json 的歌曲导入 songs 表（幂等：已有数据则跳过） */
    private static void importPlaylist(Connection c) throws Exception {
        File pl = new File(System.getProperty("user.dir"), "playlist.json");
        if (!pl.exists()) pl = new File("playlist.json");
        if (!pl.exists()) return;
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM songs")) {
            rs.next();
            if (rs.getLong(1) > 0) return;   /* 已导入过，跳过 */
        }
        List<SongRow> rows = parsePlaylist(pl);
        if (rows.isEmpty()) return;
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT IGNORE INTO songs(path, title, artist, duration, format) VALUES(?,?,?,?,?)")) {
            for (SongRow r : rows) {
                ps.setString(1, r.path);
                ps.setString(2, r.title);
                ps.setString(3, r.artist);
                ps.setDouble(4, r.duration);
                ps.setString(5, r.format);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** 记录一次播放（异步、静默）。播放器在播放成功后调用。
     *  本地 recent.json 总是写（不依赖 MySQL），MySQL 作为附加记录（连接可用时）。 */
    public static void recordPlayAsync(final String path, final String title,
                                       final String artist, final double duration) {
        recordLocal(path, title, artist, duration);
        if (!ENABLED) return;
        new Thread(() -> {
            try (Connection c = connect()) {
                long songId = findOrInsert(c, path, title, artist, duration);
                if (songId <= 0) return;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO play_history(song_id) VALUES(?)")) {
                    ps.setLong(1, songId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE songs SET play_count = play_count + 1, last_played = NOW() WHERE id = ?")) {
                    ps.setLong(1, songId);
                    ps.executeUpdate();
                }
            } catch (Throwable ignored) {}
        }, "db-record").start();
    }

    /** 最近播放的歌曲路径（按最近播放时间去重排序，最多 limit 条）。
     *  本地 recent.json 优先（不依赖 MySQL，保证功能始终可用），MySQL 有数据时补充。 */
    public static List<String> recentPaths(int limit) {
        return recentPaths(limit, true);
    }

    /** recentPaths 的可配置版本：includeMysql=false 时只读本地 recent.json（毫秒级，UI 线程可安全调用）。 */
    public static List<String> recentPaths(int limit, boolean includeMysql) {
        List<String> out = new ArrayList<>();
        /* ① 本地记录（始终可用） */
        try {
            if (LOCAL_RECENT.exists()) {
                List<String> lines = Files.readAllLines(LOCAL_RECENT.toPath(), StandardCharsets.UTF_8);
                for (String l : lines) {
                    try {
                        com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(l).getAsJsonObject();
                        String p = (o.has("path") && !o.get("path").isJsonNull()) ? o.get("path").getAsString() : null;
                        if (p == null) continue;
                        if (!out.contains(p)) out.add(p);
                        if (out.size() >= limit) break;
                    } catch (Exception ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        if (out.size() >= limit || !includeMysql) return out;
        /* ② MySQL 补充（连接可用时） */
        if (ENABLED) {
            try (Connection c = connect();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT s.path FROM play_history h JOIN songs s ON s.id = h.song_id "
                                 + "GROUP BY s.id ORDER BY MAX(h.started_at) DESC LIMIT ?")) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String p = rs.getString(1);
                        if (!out.contains(p)) out.add(p);
                        if (out.size() >= limit) break;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** 听歌报告统计结果（v3.6 X3）：MySQL 可用时完整统计；降级时 App 侧用本地 recent.json 填充 */
    public static class ReportStats {
        public long totalPlays = 0;
        public double totalDurationSec = 0;
        public long songCount = 0;
        public boolean fromMysql = false;
        public final List<Object[]> topSongs = new ArrayList<>();    /* {title, artist, path, count, durationSec} */
        public final List<Object[]> topArtists = new ArrayList<>(); /* {artist, count} */
    }

    /** 聚合听歌统计（总次数 / 总时长 / TOP 歌曲 / 常听歌手）。MySQL 不可用时返回空结构（App 侧降级）。 */
    public static ReportStats getStats() {
        ReportStats s = new ReportStats();
        if (!ENABLED) return s;
        try (Connection c = connect(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT COALESCE(SUM(play_count),0), COALESCE(SUM(duration*play_count),0), COUNT(*) FROM songs")) {
                if (rs.next()) {
                    s.totalPlays = rs.getLong(1);
                    s.totalDurationSec = rs.getDouble(2);
                    s.songCount = rs.getLong(3);
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT title, artist, path, play_count, duration FROM songs "
                            + "WHERE play_count > 0 ORDER BY play_count DESC, last_played DESC LIMIT 10")) {
                while (rs.next()) {
                    s.topSongs.add(new Object[]{ rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getDouble(5) });
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT artist, SUM(play_count) cnt FROM songs "
                            + "WHERE play_count > 0 GROUP BY artist ORDER BY cnt DESC LIMIT 8")) {
                while (rs.next()) s.topArtists.add(new Object[]{ rs.getString(1), rs.getLong(2) });
            }
            s.fromMysql = true;
        } catch (Throwable ignored) {}
        return s;
    }

    /* ============ 本地最近播放记录（recent.json，不依赖 MySQL） ============ */

    private static final File LOCAL_RECENT = new File(System.getProperty("user.dir"), "recent.json");
    private static final int RECENT_MAX = 50;

    private static void recordLocal(String path, String title, String artist, double duration) {
        try {
            List<String> lines = new ArrayList<>();
            if (LOCAL_RECENT.exists()) {
                lines = new ArrayList<>(Files.readAllLines(LOCAL_RECENT.toPath(), StandardCharsets.UTF_8));
            }
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("path", path);
            o.addProperty("title", title);
            o.addProperty("artist", artist);
            o.addProperty("duration", duration);
            final String target = path;
            lines.removeIf(l -> {
                try { return com.google.gson.JsonParser.parseString(l).getAsJsonObject().get("path").getAsString().equals(target); }
                catch (Exception e) { return false; }
            });
            lines.add(0, o.toString());
            while (lines.size() > RECENT_MAX) lines.remove(lines.size() - 1);
            Files.write(LOCAL_RECENT.toPath(), lines, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {}
    }

    private static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"':  sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') { sb.append(c); continue; }
            if (i + 1 >= s.length()) break;
            char n = s.charAt(++i);
            switch (n) {
                case '\\': sb.append('\\'); break;
                case '"':  sb.append('"'); break;
                case 'n':  sb.append('\n'); break;
                case 'r':  sb.append('\r'); break;
                case 't':  sb.append('\t'); break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try { sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; }
                        catch (Exception e) { sb.append(n); }
                    }
                    break;
                default: sb.append(n);
            }
        }
        return sb.toString();
    }

    private static long findOrInsert(Connection c, String path, String title,
                                     String artist, double duration) throws Exception {
        try (PreparedStatement q = c.prepareStatement("SELECT id FROM songs WHERE path = ?")) {
            q.setString(1, path);
            try (ResultSet rs = q.executeQuery()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        try (PreparedStatement ins = c.prepareStatement(
                "INSERT IGNORE INTO songs(path, title, artist, duration) VALUES(?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ins.setString(1, path);
            ins.setString(2, title);
            ins.setString(3, artist);
            ins.setDouble(4, duration);
            ins.executeUpdate();
            try (ResultSet keys = ins.getGeneratedKeys()) {
                if (keys.next()) return keys.getLong(1);
            }
        }
        return 0;
    }

    /* ============ 极简 JSON 解析（playlist.json 由 json.dumps(ensure_ascii=True) 生成，ASCII 安全） ============ */

    private static final class SongRow {
        String path = "", title = "", artist = "", format = "";
        double duration = 0;
    }

    private static List<SongRow> parsePlaylist(File f) throws Exception {
        List<SongRow> rows = new ArrayList<>();
        try (java.io.Reader r = new java.io.InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
            if (!root.has("songs")) return rows;
            com.google.gson.JsonArray arr = root.getAsJsonArray("songs");
            for (com.google.gson.JsonElement el : arr) {
                com.google.gson.JsonObject o = el.getAsJsonObject();
                SongRow row = new SongRow();
                row.path = (o.has("path") && !o.get("path").isJsonNull()) ? o.get("path").getAsString() : "";
                row.title = (o.has("title") && !o.get("title").isJsonNull()) ? o.get("title").getAsString() : "";
                row.artist = (o.has("artist") && !o.get("artist").isJsonNull()) ? o.get("artist").getAsString() : "";
                row.format = (o.has("format") && !o.get("format").isJsonNull()) ? o.get("format").getAsString() : "";
                row.duration = (o.has("duration") && !o.get("duration").isJsonNull()) ? o.get("duration").getAsDouble() : 0;
                rows.add(row);
            }
        }
        return rows;
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t'
                || s.charAt(i) == '\r' || s.charAt(i) == '\n')) i++;
        return i;
    }

    /** 读取从 pos[0] 开始的 JSON 字符串（处理反斜杠引号与 Unicode 转义），pos[0] 更新为结束引号后的位置 */
    private static String readString(String s, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int i = pos[0] + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == 'u') {
                    try {
                        sb.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                    } catch (Exception ignored) {}
                    i += 6;
                } else {
                    sb.append(n);
                    i += 2;
                }
            } else if (c == '"') {
                pos[0] = i + 1;
                return sb.toString();
            } else {
                sb.append(c);
                i++;
            }
        }
        pos[0] = i;
        return sb.toString();
    }

    /* ============ 命令行入口（供手动初始化 / 验证） ============ */

    public static void main(String[] args) {
        init();
        if (ENABLED) {
            System.out.println("[OK] MySQL 已连接，数据库：" + DB_NAME
                    + "（" + DB_USER + "@" + DB_HOST + ":" + DB_PORT + "）");
            try (Connection c = connect();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM songs")) {
                rs.next();
                System.out.println("[OK] songs 表歌曲数：" + rs.getLong(1));
            } catch (Exception e) {
                System.out.println("[WARN] 统计失败：" + e.getMessage());
            }
        } else {
            System.out.println("[FAIL] 无法连接 MySQL，请检查：");
            System.out.println("  1. MySQL80 服务是否运行");
            System.out.println("  2. db.properties 中的账号密码是否正确（当前 user=" + DB_USER + "）");
            System.out.println("  3. 端口 3306 是否被占用");
        }
    }
}
