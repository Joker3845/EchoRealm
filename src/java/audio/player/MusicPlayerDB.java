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

/**
 * MusicPlayerDB — 聆境的本地曲库数据库（SQLite，嵌入式，零配置）。
 *
 * 4.1 起从 MySQL 换成 SQLite：数据库文件固定在用户数据目录
 *   %APPDATA%\EchoRealm\music.db
 * 不需要安装任何数据库服务，首次运行自动建库建表；任何异常都静默降级，不影响播放。
 *
 * 表：songs（歌曲 + 播放次数）/ play_history（播放历史）/ favorites（收藏歌单）/ song_meta（BPM/调性）
 *
 * 用法（手动初始化 / 验证）：
 *   java -cp "classes;lib\*" audio.player.MusicPlayerDB init
 */
public class MusicPlayerDB {

    /** 数据库是否已成功启用（供播放器查询） */
    public static volatile boolean ENABLED = false;

    private static final File DB_FILE = new File(AppPaths.DATA_DIR, "music.db");

    private static String url() {
        return "jdbc:sqlite:" + DB_FILE.getAbsolutePath();
    }

    private static Connection connect() throws Exception {
        try { Class.forName("org.sqlite.JDBC"); } catch (Throwable ignored) {}
        File parent = DB_FILE.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        Connection c = DriverManager.getConnection(url());
        try (Statement st = c.createStatement()) { st.execute("PRAGMA busy_timeout=3000"); }
        return c;
    }

    /** 幂等初始化：确保库表存在；歌曲表为空时导入 playlist.json。任何失败都静默降级。 */
    public static void init() {
        try (Connection c = connect()) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS songs ("
                        + "  id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "  path TEXT NOT NULL UNIQUE,"
                        + "  title TEXT NOT NULL DEFAULT '',"
                        + "  artist TEXT NOT NULL DEFAULT '',"
                        + "  album TEXT NOT NULL DEFAULT '',"
                        + "  duration REAL NOT NULL DEFAULT 0,"
                        + "  format TEXT NOT NULL DEFAULT '',"
                        + "  size_bytes INTEGER NOT NULL DEFAULT 0,"
                        + "  play_count INTEGER NOT NULL DEFAULT 0,"
                        + "  last_played TEXT,"
                        + "  created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')))");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_songs_title ON songs(title)");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_songs_artist ON songs(artist)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS play_history ("
                        + "  id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "  song_id INTEGER NOT NULL,"
                        + "  started_at TEXT NOT NULL DEFAULT (datetime('now','localtime')),"
                        + "  played_to REAL NOT NULL DEFAULT 0)");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_history_song ON play_history(song_id)");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_history_started ON play_history(started_at)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS favorites ("
                        + "  id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "  song_id INTEGER NOT NULL,"
                        + "  list_name TEXT NOT NULL DEFAULT '默认歌单',"
                        + "  added_at TEXT NOT NULL DEFAULT (datetime('now','localtime')),"
                        + "  UNIQUE(song_id, list_name))");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS song_meta ("
                        + "  path TEXT PRIMARY KEY,"
                        + "  bpm REAL,"
                        + "  mkey TEXT,"
                        + "  updated TEXT)");
            }
            importPlaylist(c);
            ENABLED = true;
        } catch (Throwable t) {
            ENABLED = false;
        }
    }

    /** 歌曲表为空时，把 playlist.json 的歌曲导入 songs 表（幂等：已有数据则跳过） */
    private static void importPlaylist(Connection c) throws Exception {
        File pl = new File(AppPaths.DATA_DIR, "playlist.json");
        if (!pl.exists()) return;
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM songs")) {
            rs.next();
            if (rs.getLong(1) > 0) return;   /* 已导入过，跳过 */
        }
        List<SongRow> rows = parsePlaylist(pl);
        if (rows.isEmpty()) return;
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT OR IGNORE INTO songs(path, title, artist, duration, format) VALUES(?,?,?,?,?)")) {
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
     *  本地 recent.json 总是写，SQLite 作为附加记录（可用时）。 */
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
                        "UPDATE songs SET play_count = play_count + 1, last_played = datetime('now','localtime') WHERE id = ?")) {
                    ps.setLong(1, songId);
                    ps.executeUpdate();
                }
            } catch (Throwable ignored) {}
        }, "db-record").start();
    }

    /** BPM / 调性写入 song_meta（SQLite，幂等 upsert；失败静默） */
    public static void saveMeta(final String path, final double bpm, final String key) {
        if (!ENABLED || path == null) return;
        try (Connection c = connect();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO song_meta(path,bpm,mkey,updated) VALUES(?,?,?,datetime('now','localtime')) "
                             + "ON CONFLICT(path) DO UPDATE SET bpm=excluded.bpm, mkey=excluded.mkey, updated=excluded.updated")) {
            ps.setString(1, path);
            if (bpm > 0) ps.setDouble(2, bpm); else ps.setNull(2, java.sql.Types.DOUBLE);
            ps.setString(3, key == null ? "" : key);
            ps.executeUpdate();
        } catch (Throwable ignored) {}
    }

    /** 最近播放的歌曲路径（按最近播放时间去重排序，最多 limit 条）。
     *  本地 recent.json 优先（保证功能始终可用），SQLite 有数据时补充。 */
    public static List<String> recentPaths(int limit) {
        return recentPaths(limit, true);
    }

    /** recentPaths 的可配置版本：includeDb=false 时只读本地 recent.json（毫秒级，UI 线程可安全调用）。 */
    public static List<String> recentPaths(int limit, boolean includeDb) {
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
        if (out.size() >= limit || !includeDb) return out;
        /* ② SQLite 补充 */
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

    /** 听歌报告统计结果：数据库可用时完整统计；降级时 App 侧用本地 recent.json 填充 */
    public static class ReportStats {
        public long totalPlays = 0;
        public double totalDurationSec = 0;
        public long songCount = 0;
        public boolean fromMysql = false;   /* 字段名沿用旧名（现表示来自 SQLite） */
        public final List<Object[]> topSongs = new ArrayList<>();    /* {title, artist, path, count, durationSec} */
        public final List<Object[]> topArtists = new ArrayList<>(); /* {artist, count} */
    }

    /** 聚合听歌统计（总次数 / 总时长 / TOP 歌曲 / 常听歌手）。数据库不可用时返回空结构（App 侧降级）。 */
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

    /* ============ 本地最近播放记录（recent.json） ============ */

    private static final File LOCAL_RECENT = new File(AppPaths.DATA_DIR, "recent.json");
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

    private static long findOrInsert(Connection c, String path, String title,
                                     String artist, double duration) throws Exception {
        try (PreparedStatement q = c.prepareStatement("SELECT id FROM songs WHERE path = ?")) {
            q.setString(1, path);
            try (ResultSet rs = q.executeQuery()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        try (PreparedStatement ins = c.prepareStatement(
                "INSERT OR IGNORE INTO songs(path, title, artist, duration) VALUES(?,?,?,?)",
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

    /* ============ playlist.json 解析 ============ */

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

    /* ============ 命令行入口（供手动初始化 / 验证） ============ */

    public static void main(String[] args) {
        init();
        if (ENABLED) {
            System.out.println("[OK] SQLite 曲库已就绪：" + DB_FILE.getAbsolutePath());
            try (Connection c = connect();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM songs")) {
                rs.next();
                System.out.println("[OK] songs 表歌曲数：" + rs.getLong(1));
            } catch (Exception e) {
                System.out.println("[WARN] 统计失败：" + e.getMessage());
            }
        } else {
            System.out.println("[FAIL] SQLite 初始化失败：" + DB_FILE.getAbsolutePath());
            System.out.println("  请确认 lib\\ 下有 sqlite-jdbc 与 slf4j 的 jar，且数据目录可写");
        }
    }
}