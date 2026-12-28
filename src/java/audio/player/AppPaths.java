package audio.player;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * AppPaths — 程序目录 / 用户数据目录 / 输出目录 的统一入口。
 *
 * 约定（4.1 起）：
 *   APP_DIR   程序所在目录（源码仓库根，或打包版的 app\）——只读，随版本替换
 *   DATA_DIR  用户数据目录 %APPDATA%\EchoRealm ——配置、歌单、缓存、数据库、日志都写这里
 *   OUT_DIR   人声分离 / 混音台 / AI 换声等大文件输出根目录，默认 DATA_DIR\output
 *
 * 可用系统属性或环境变量覆盖（便携模式）：
 *   -Dechorealm.data=<dir> / ECHOREALM_DATA_DIR=<dir>
 *   -Dechorealm.out=<dir>  / ECHOREALM_OUT_DIR=<dir>
 *   ECHOREALM_PYTHON=<python.exe> 指定 Python，ECHOREALM_FFMPEG=<ffmpeg.exe> 指定 ffmpeg
 *   ECHOREALM_AI_DIR=<dir> 指定 ai-vocal（AI 换声 RVC）工作目录
 *
 * 老版本曾把数据直接写在程序目录（app\）里，首次启动新版本时会自动把老数据搬到 DATA_DIR。
 */
public final class AppPaths {

    /** 程序目录（只读资源：jar / python 脚本 / ffmpeg / dll / 图标） */
    public static final String APP_DIR;
    /** 用户数据目录（%APPDATA%\EchoRealm） */
    public static final String DATA_DIR;
    /** 音频成品输出根目录 */
    public static final String OUT_DIR;

    private AppPaths() {}

    static {
        APP_DIR = detectAppDir();
        DATA_DIR = detectDataDir();
        ensureDir(DATA_DIR);
        migrateLegacyData();
        String out = firstNonEmpty(System.getProperty("echorealm.out"), System.getenv("ECHOREALM_OUT_DIR"));
        OUT_DIR = (out != null) ? out : new File(DATA_DIR, "output").getAbsolutePath();
        ensureDir(OUT_DIR);
    }

    /* ---------- 程序目录定位：exe/jar 挪地方也能跑 ---------- */
    private static String detectAppDir() {
        try {
            java.net.URI uri = AppPaths.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            File f = new File(uri);
            if (f.isFile()) f = f.getParentFile();
            /* 打包版布局：jar 在 app\，转码脚本 / 引擎都在 app\ 里 */
            if (f != null && "app".equalsIgnoreCase(f.getName())) {
                if (new File(f, "src\\python\\transcode.py").exists()
                        || new File(f, "audio_engine.dll").exists()) {
                    return f.getAbsolutePath();
                }
            }
            /* 开发版布局：jar 在 classes/dist 下，向上找含 src\python 的仓库根 */
            File d = f;
            while (d != null) {
                if (new File(d, "src\\python\\transcode.py").exists()
                        || new File(d, "audio_engine.dll").exists()) return d.getAbsolutePath();
                d = d.getParentFile();
            }
        } catch (Throwable ignored) {}
        try {
            File d = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
            while (d != null) {
                if (new File(d, "src\\python\\transcode.py").exists()
                        || new File(d, "audio_engine.dll").exists()) return d.getAbsolutePath();
                d = d.getParentFile();
            }
        } catch (Throwable ignored) {}
        return System.getProperty("user.dir", ".");
    }

    /* ---------- 用户数据目录：默认 %APPDATA%\EchoRealm ---------- */
    private static String detectDataDir() {
        String override = firstNonEmpty(System.getProperty("echorealm.data"), System.getenv("ECHOREALM_DATA_DIR"));
        if (override != null) return new File(override).getAbsolutePath();
        String appdata = System.getenv("APPDATA");
        if (appdata == null || appdata.trim().isEmpty()) appdata = System.getProperty("user.home", ".");
        return new File(appdata, "EchoRealm").getAbsolutePath();
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.trim().isEmpty()) return a.trim();
        if (b != null && !b.trim().isEmpty()) return b.trim();
        return null;
    }

    public static void ensureDir(String dir) {
        try {
            File f = new File(dir);
            if (!f.exists()) f.mkdirs();
        } catch (Throwable ignored) {}
    }

    /* ---------- 老版本数据迁移（程序目录 -> DATA_DIR），只做一次、只读复制 ---------- */
    private static void migrateLegacyData() {
        try {
            final String[] legacyFiles = {
                "config.properties", "playlist.json", "recent.json", "favorites.json",
                "music_meta.json", "fingerprints.json", "loudness.json", "hotkey_config.json",
                "mini_player.json", "mixpresets.json", "mix_window.json", "mix_fx_window.json",
                "mood.properties", "tuning_presets.json", "chord_lib.json"
            };
            final String[] legacyDirs = {
                "covers", "chords", "melodies", "transcribed", "composer_projects", "recordings", "samples"
            };
            File marker = new File(DATA_DIR, ".migrated");
            if (marker.exists()) return;
            if (new File(DATA_DIR, "config.properties").exists()) return;
            if (APP_DIR.equals(DATA_DIR)) return;
            File appDir = new File(APP_DIR);
            File parent = appDir.getParentFile();
            /* 候选老位置：app\（打包版数据曾写这里）与 安装根\（编曲台/独立触发的数据） */
            List<File> roots = new ArrayList<>();
            roots.add(appDir);
            if (parent != null && !parent.equals(appDir)) roots.add(parent);
            boolean migrated = false;
            for (File root : roots) {
                for (String n : legacyFiles) {
                    File src = new File(root, n);
                    File dst = new File(DATA_DIR, n);
                    if (src.isFile() && !dst.exists()) {
                        try {
                            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            migrated = true;
                        } catch (Throwable ignored) {}
                    }
                }
                for (String d : legacyDirs) {
                    File src = new File(root, d);
                    File dst = new File(DATA_DIR, d);
                    if (src.isDirectory() && !dst.exists()) {
                        try {
                            copyDir(src.toPath(), dst.toPath());
                            migrated = true;
                        } catch (Throwable ignored) {}
                    }
                }
            }
            if (migrated) {
                Files.write(marker.toPath(),
                        ("migrated from " + APP_DIR).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private static void copyDir(final Path src, final Path dst) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, dst.resolve(src.relativize(file)), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /* ---------- 外部工具解析：Python / ffmpeg / ai-vocal ---------- */

    /** Python 候选：环境变量 ECHOREALM_PYTHON → 随包 python3147 → PATH 里的 python / python3 */
    public static String[] pythonCandidates() {
        List<String> l = new ArrayList<>();
        String env = System.getenv("ECHOREALM_PYTHON");
        if (env != null && !env.trim().isEmpty()) l.add(env.trim());
        try {
            l.add(new File(APP_DIR, "..\\python3147\\python.exe").getAbsolutePath());
            l.add(new File(APP_DIR, "python3147\\python.exe").getAbsolutePath());
            l.add(new File(APP_DIR, "..\\..\\python3147\\python.exe").getAbsolutePath());
        } catch (Throwable ignored) {}
        l.add("python");
        l.add("python3");
        return l.toArray(new String[0]);
    }

    /** ffmpeg：环境变量 ECHOREALM_FFMPEG → app\bin\ffmpeg.exe → 安装根\bin\ffmpeg.exe → PATH 里的 ffmpeg */
    public static String findFfmpeg() {
        String env = System.getenv("ECHOREALM_FFMPEG");
        if (env != null && new File(env.trim()).isFile()) return env.trim();
        String[] rel = {"bin\\ffmpeg.exe", "app\\bin\\ffmpeg.exe", "..\\bin\\ffmpeg.exe", "..\\app\\bin\\ffmpeg.exe"};
        for (String r : rel) {
            try {
                File f = new File(new File(APP_DIR), r).getCanonicalFile();
                if (f.isFile()) return f.getAbsolutePath();
            } catch (Throwable ignored) {}
        }
        return "ffmpeg";
    }

    /** AI 换声（RVC）工作目录：ECHOREALM_AI_DIR → app\ai-vocal → 安装根\ai-vocal → 数据目录\ai-vocal */
    public static String findAiBase() {
        String env = System.getenv("ECHOREALM_AI_DIR");
        if (env != null && new File(env.trim()).isDirectory()) return new File(env.trim()).getAbsolutePath();
        File[] cands = {
            new File(APP_DIR, "ai-vocal"),
            new File(APP_DIR, "..\\ai-vocal"),
            new File(APP_DIR, "..\\..\\ai-vocal"),
            new File(DATA_DIR, "ai-vocal")
        };
        for (int i = 0; i < cands.length - 1; i++) {
            File f = cands[i];
            try {
                if (f.isDirectory() && new File(f, "ai_covers.py").exists()) return f.getCanonicalPath();
            } catch (Throwable ignored) {}
        }
        for (File f : new File[]{cands[0], cands[1], cands[3]}) {
            if (f.isDirectory()) return f.getAbsolutePath();
        }
        return cands[1].getAbsolutePath();
    }

    /** 随包 / 仓库里的 python 脚本目录 */
    public static String script(String name) {
        return APP_DIR + "\\src\\python\\" + name;
    }
}