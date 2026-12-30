package audio.player;

import static audio.player.Theme.*;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.*;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

/* 聆境主程序（Java/Swing 写的），界面和流程都在这一个大类里：
 * 歌库列表、歌词、均衡器、播放记忆这些全都在这。
 * 底层播放靠 C 写的 audio_engine.dll（JNI），扫描/转码丢给 Python 脚本干。 */
public class MusicPlayerApp {

    /* 目录约定（4.1 起统一收口到 AppPaths）：
     *   BASE_DIR = 程序目录（只读：jar / 脚本 / ffmpeg / dll / 图标）
     *   USER_DIR = 用户数据目录 %APPDATA%\EchoRealm（config、歌单、缓存、数据库、日志）
     * 老版本写在程序目录里的数据，首次启动时由 AppPaths 自动搬到 USER_DIR。 */
    private static final String BASE_DIR = AppPaths.APP_DIR;

    private static final String USER_DIR = AppPaths.DATA_DIR;

    /* 找带 mutagen 的 python（扫描时长靠它）：候选由 AppPaths 统一给出（ECHOREALM_PYTHON / 随包 python3147 / PATH） */
    private static String detectPython() {
        String[] cands = AppPaths.pythonCandidates();
        for (String c : cands) {
            try {
                Process p = new ProcessBuilder(c, "-c", "import mutagen")
                        .redirectErrorStream(true).start();
                if (p.waitFor() == 0) return c;
            } catch (Exception ignored) {}
        }
        return "python";
    }

    /** 指定解释器能否 import 某模块（AI 功能执行前的环境提示用） */
    private static boolean pyHasModule(String py, String mod) {
        try {
            Process p = new ProcessBuilder(py, "-c", "import " + mod)
                    .redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    /* AI 换声的解释器（RVC/torch）：随包 python3147，没有就回退 PATH 里的 python */
    private static String detectRvcPython() {
        String[] cands = AppPaths.pythonCandidates();
        for (String c : cands) {
            if ("python".equals(c) || "python3".equals(c)) continue;
            if (new File(c).exists()) return c;
        }
        return "python";
    }

    /* Basic Pitch 解释器探测：优先环境变量/随包，再 PATH 里的 python、python3.11；都没有就退回 RVC_PY */
    private static String detectBasicPitchPython() {
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<>();
        for (String c : AppPaths.pythonCandidates()) {
            if ("python".equals(c) || "python3".equals(c) || new File(c).isFile()) cands.add(c);
        }
        cands.add("python3.11");
        for (String c : cands) {
            if (pyHasModule(c, "basic_pitch")) return c;
        }
        return detectRvcPython();
    }

    /* 和弦识别的解释器：需要 numpy（chord_detect.py 是纯 numpy 管线，和 bpm_detect 一个套路）。 */
    private static String detectChordPython() {
        String[] cands = AppPaths.pythonCandidates();
        for (String c : cands) {
            try {
                Process p = new ProcessBuilder(c, "-c", "import numpy")
                        .redirectErrorStream(true).start();
                if (p.waitFor() == 0) return c;
            } catch (Exception ignored) {}
        }
        return PYTHON;
    }

    /* AI 换声工作目录：安装根\ai-vocal 或 app\ai-vocal */
    private static String detectAiBase() {
        return AppPaths.findAiBase();
    }

    private static final String PYTHON = detectPython();
    private static final String SCANNER = BASE_DIR + "\\src\\python\\scan_music.py";
    private static final String NAME_FIXER = BASE_DIR + "\\src\\python\\fix_broken_names.py";   /* u0026 乱名清洗（多歌手合唱） */
    private static final String TRANSCODER = BASE_DIR + "\\src\\python\\transcode.py";
    private static final String FETCHER = BASE_DIR + "\\src\\python\\fetch_lyric.py";
    private static final String VOCAL_SPLITTER = BASE_DIR + "\\src\\python\\vocal_split.py";
    private static final String BPM_DETECTOR = BASE_DIR + "\\src\\python\\bpm_detect.py";
    private static final String FINGERPRINTER = BASE_DIR + "\\src\\python\\fingerprint.py";
    private static final String FINGERPRINTS = USER_DIR + "\\fingerprints.json";   /* 音频指纹持久化缓存 */
    private static final String LOUDNESS_SCRIPT = BASE_DIR + "\\src\\python\\loudness.py";
    private static final String LOUDNESS_JSON = USER_DIR + "\\loudness.json";      /* 歌曲响度缓存 */
    private static final String TRANSLATOR = BASE_DIR + "\\src\\python\\translate_lyric.py";
    private static final String CHORD_SCRIPT = BASE_DIR + "\\src\\python\\chord_detect.py";   /* 智能和弦识别（复用 bpm_detect 的 chroma 管线，本地离线） */
    private static final String CHORD_DIR = USER_DIR + "\\chords";                            /* 和弦识别结果缓存（按歌曲 MD5 的 JSON） */
    private static final String CHORD_PY = detectChordPython();                               /* 和弦识别解释器（需 numpy） */
    private static final String MELODY_SCRIPT = BASE_DIR + "\\src\\python\\melody_detect.py"; /* 人声旋律 MIDI 提取（Basic Pitch contour，Python311） */
    private static final String MELODY_DIR = USER_DIR + "\\melodies";                         /* 人声旋律结果缓存（<md5>.mid + <md5>.json，右键秒开不重跑） */
    /* ffmpeg：环境变量 ECHOREALM_FFMPEG → app\bin\ffmpeg.exe → 安装根\bin\ffmpeg.exe → PATH */
    private static final String FFMPEG = AppPaths.findFfmpeg();

    /* 分离成品统一输出根目录（4.1 起放用户数据目录 %APPDATA%\EchoRealm\output，可用 ECHOREALM_OUT_DIR 覆盖） */
    private static final String OUT_ROOT = AppPaths.OUT_DIR;

    /* ---- AI 换声（RVC 变声） ---- */
    private static final String RVC_PY = detectRvcPython();                /* RVC 专用解释器（torch 装在这里） */
    /* 扒谱/旋律（Basic Pitch，需要 TensorFlow）的解释器：找系统里第一个装得上 basic_pitch 的 Python；
     * 随包 Python 3.14 装不了 TF，所以本机照旧用系统 Python 3.11 —— 找不到时退回 RVC_PY，由脚本报错提示。 */
    private static final String BASIC_PY = detectBasicPitchPython();
    private static final String AI_BASE = detectAiBase();                  /* ai-vocal 工作目录 */
    private static final String AI_COVERS = AI_BASE + "\\ai_covers.py";
    private static final String AI_WORK_DIR = AI_BASE;
    private static final String AI_OUT_DIR = OUT_ROOT + "\\ai_cover";      /* AI 换声成品，统一进输出根目录 */
    private static final String AI_MODEL = "jay2004.pth";          /* 周杰伦 2004 巅峰期模型 */
    private static final String AI_INDEX = "Jay2004_v2.index";
    private volatile boolean aiWorking = false;                    /* AI 换声进行中防重入 */
    private static final String CACHE_DIR = USER_DIR + "\\cache";
    private static final String VOCAL_DIR = OUT_ROOT + "\\vocals";   /* AI 人声分离缓存（人声版/伴奏版/KTV版/变调缓存） */
    /* playlist.json 跟着 USER_DIR（exe 所在目录）走：打包版就算装在只读位置，
     * 扫描写文件也不会挂；换目录分发时，歌库索引自动跟着 exe 走。 */
    private static final String PLAYLIST = USER_DIR + "\\playlist.json";
    private static final String FAVORITES = USER_DIR + "\\favorites.json";   /* 2.1 功能④：我的收藏 */
    private static final String CONFIG = USER_DIR + "\\config.properties";
    private static final String[] EQ_NAMES = {"31.5", "63", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"};

    /* ---- 白色简洁主题色（跟安卓版对齐） ---- */

    private static volatile MusicPlayerApp APP = null;   /* 崩溃兜底用：异常时也能保存状态 */
    private JFrame frame;
    private DefaultListModel<Song> listModel = new DefaultListModel<>();
    private JTable songTable;
    private SongTableModel songTableModel;
    private final java.util.Set<String> checkedPaths = new java.util.HashSet<>();   /* X4：批量勾选歌曲路径 */
    private final java.util.ArrayDeque<Song> batchSplitQueue = new java.util.ArrayDeque<>();   /* X4：批量 AI 分离队列 */
    private boolean batchSplitting = false;
    private int batchSplitOk = 0, batchSplitFail = 0, batchSplitTotal = 0;
    private JPanel batchToolbarRow;              /* X4：批量操作工具栏行 */
    private JLabel batchSelLabel;
    private JButton batchDelBtn, batchSplitBtn, batchInstBtn;
    /* 歌库一键字母排序：按歌名/歌手拼音 A→Z，再点一次切 Z→A；sorter 引用供按钮直接驱动 */
    private javax.swing.table.TableRowSorter<SongTableModel> songSorter;
    private int songSortCol = 0;        /* 0=未排序 1=歌名 2=歌手 */
    private boolean songSortAsc = true;
    private JButton sortTitleBtn, sortArtistBtn;
    private String lastScanDir = null;      /* 4.2：上次扫描的音乐目录，启动自动增量扫，有新歌自动进库 */
    private volatile int batchSplitKind = 0;   /* 4.0：批量分离类型 0=人声版 1=不插电伴奏版 */
    /* 4.0 AI 小5：AI 总开关（关闭后歌库/编曲台所有 AI 入口拒绝，面板按钮置灰） */
    public static volatile boolean AI_ENABLED = true;
    /* 4.0 AI 小1/小2：任务进度面板数据——取消标记 / 当前运行进程 / 运行歌曲名 */
    private volatile boolean batchCancelFlag = false;
    private volatile Process batchProc = null;
    private volatile String batchCurrentDisp = null;
    private JDialog aiTaskDlg = null;
    private javax.swing.Timer aiTaskTimer = null;
    private JLabel aiRunLab, aiStatLab;
    private JList<String> aiQueueList;
    private JProgressBar aiRunBar;
    private JToggleButton aiToggleBtn = null;
    private JLabel tableTitleRef;
    private JTextField searchField;
    private JComboBox<String> bpmFilterBox;   /* 4.0.1 加强记忆：提升为字段便于恢复筛选状态 */
    private JLabel statusLabel = new JLabel("请选择音乐文件夹");
    private JSlider volumeSlider = new JSlider(0, 100, 80);
    private JSlider balanceSlider = new JSlider(-100, 100, 0);   /* 声道平衡：左/右 */
    private JLabel engineLabel;
    private CoverPanel coverPanel;
    private JButton pinBtn;
    private TrayIcon trayIcon;
    private LyricOverlay lyricOverlay;
    private JButton lyricBtn;
    private JLabel bottomTitle = new JLabel("未在播放");
    private JLabel bottomArtist = new JLabel("聆境");
    private JPanel navLocalItem;    /* 左侧导航：「本地音乐」项 */
    private JPanel navRecentItem;   /* 左侧导航：「最近播放」项 */
    private JPanel navSplitItem;    /* 左侧导航：「已分离」项（有人声/乐器缓存的歌） */
    private JPanel navAiItem;       /* 左侧导航：「AI换声」项（AI 换声完成的歌） */
    private JPanel navFavItem;      /* 左侧导航：「我的收藏」项（2.1 功能④） */
    private final java.util.LinkedHashSet<String> favPaths = new java.util.LinkedHashSet<>();   /* 收藏歌曲路径 */
    /* ---- 迷你悬浮窗（置顶小窗，听歌时不挡事） ---- */
    private javax.swing.JFrame miniWin;   /* 独立无边框窗口，不受主窗口最小化影响 */
    private JLabel miniTitle, miniArtist;
    private CoverPanel miniCoverL;   /* 迷你窗口封面：裁剪填满不变形 */
    private RoundIconButton miniPlayBtn;
    private FlatTextButton miniBtn;               /* 主界面「迷你」开关 */
    private RoundedButton composeBtn;              /* 主界面「编曲台」开关（3.0：绿色主按钮） */
    private RoundedButton masterBtn;               /* 主界面「母带」入口（3.0 · D3：一键母带处理） */
    private File masterPreviewFile;                /* 母带预览临时 WAV */
    private boolean masterPreviewIsCurrent = false;/* 正在播放的是母带预览 */
    private long masterABPos = 0;                  /* A/B 对比记忆位置 */
    private boolean masterBusy = false;            /* 母带后台处理中 */
    private boolean miniVisible = false;
    /* ---- X1 迷你播放器增强（v3.5）：进度条 / 缩放 / 最小化 / 状态持久化 ---- */
    private static final String MINI_FILE = USER_DIR + "\\mini_player.json";
    private MiniProgressBar miniBar;                /* 迷你窗进度条（可点击跳转） */
    private volatile boolean miniDraggingBar = false;   /* 迷你进度条拖动中：tick 不覆盖 */
    private int miniLastSt = -1;                    /* 迷你窗上次播放状态（tick 变化时刷新按钮） */
    /* ---- X5 定时睡眠+环境音（v3.8） ---- */
    private int sleepMode = 0;                      /* 0=关 1=播完当前曲 2=定时分钟 */
    private long sleepUntil = -1;                   /* 定时截止时间戳（-1=未启用） */
    private JButton sleepBtn;                       /* 底栏「定时」按钮 */
    private JButton ambienceBtn;                    /* 底栏「环境音」按钮 */
    private int ambienceVolume = 50;                /* 环境音音量 % */
    private final AmbienceEngine ambience = new AmbienceEngine();
    private javax.swing.Timer sleepUiTimer;         /* 定时倒计时显示刷新（秒级） */
    /* ---- M4 立体声增强（v3.9） ---- */
    private JSlider mixWidthSlider;                 /* 混音台立体声宽度 0-200% */
    private JSlider mixPanSlider;                   /* 混音台声像全景 -100~+100 */
    private JLabel mixWidthLab, mixPanLab;          /* 对应数值标签 */
    /* ---- M3 节奏延迟（v3.10） ---- */
    private JComboBox<String> mixDelayNote;         /* 延迟时值 1/4 1/8 1/16 1/32 附点 */
    private JSlider mixDelayFbSlider;               /* 反馈 0-90% */
    private JSlider mixDelayMixSlider;              /* 干湿比 0-100% */
    private JLabel mixDelayBpmLabel;                /* 当前歌曲 BPM 提示 */
    /* ---- M1 压缩器（v3.10 攒批期内） ---- */
    private JToggleButton mixCompToggle;            /* 压缩器开关 */
    private JSlider mixCompThSlider;                /* 阈值 -60~0 dB */
    private JSlider mixCompRatioSlider;             /* 比率 1.0~8.0 */
    private JSlider mixCompAttSlider;               /* Attack 1-50 ms */
    private JSlider mixCompRelSlider;               /* Release 50-500 ms */
    private JSlider mixCompMakeupSlider;            /* 补偿增益 -6~+12 dB */
    private JProgressBar mixCompInMeter, mixCompOutMeter;  /* 输入/输出电平表 */
    /* ---- M2 智能降噪（v3.10 攒批期内） ---- */
    private JToggleButton mixNoiseToggle;          /* 降噪开关 */
    private JComboBox<String> mixNoiseMode;        /* 模式：噪声门 / 智能去噪 */
    private JSlider mixNoiseThSlider;              /* 阈值/灵敏度 -90~-30 dB */
    private JSlider mixNoiseDepthSlider;           /* 深度/强度 0-100% */
    /* ---- M5 母带链（v3.12 攒批期内） ---- */
    private JToggleButton mixMasterToggle;         /* 母带链开关 */
    private JComboBox<String> mixMasterTarget;     /* 目标响度 -16/-14/-12 LUFS */
    private JComboBox<String> mixMasterStrength;   /* 强度：轻柔/标准/强力 */
    private JLabel mixMasterLufsLabel;             /* 处理前后 LUFS 显示 */
    /* ---- X3 听歌报告（v3.6） ---- */
    private JPanel navReportItem;                   /* 导航「听歌报告」 */
    private JPanel navSmartItem;                    /* 4.3：导航「智能歌单」 */
    private JPanel smartFilterRow;                  /* 4.3：智能歌单规则行 */
    private RoundedButton[] smartFilterBtns = new RoundedButton[4];
    private int smartFilter = 0;
    private static final String[] SMART_FILTER_NAMES = {"跑步燃曲", "安静放松", "高能热歌", "深夜耳语"};
    private static final String[] SMART_FILTER_DESC = {
            "跑步燃曲：BPM 120-190，按节奏从快到慢排",
            "安静放松：BPM 低于 100（没测 BPM 的看响度 ≤ -15 LUFS），由慢到快",
            "高能热歌：响度 ≥ -12 LUFS 或 BPM ≥ 150，最炸的排前面",
            "深夜耳语：响度 ≤ -16 LUFS 或 BPM ≤ 85，最轻的排前面"
    };
    private JPanel headCards, bodyCards;            /* 主内容区表格卡片容器（保持原有表格布局） */
    private boolean reportInited = false;           /* 4.0.1：报告卡片首次点击时惰性构建 */
    private JLabel reportRefreshing;
    private JLabel statPlays, statTime, statSongs;
    private JTable reportTopTable;
    private ReportBarPanel reportBar;
    private ReportPiePanel reportPie;
    private Object[] lastReport;                    /* 最近一次统计结果（导出用） */
    private String lastReportDir;                   /* 导出 HTML 记忆目录 */
    private JPanel splitFilterRow;  /* 「已分离」视图的细分筛选行 */
    private RoundedButton[] splitFilterBtns = new RoundedButton[5];
    private int splitFilter = 0;    /* 0=全部 1=人声 2=不插电 3=混音台 4=全部分离 */
    private static final String[] SPLIT_FILTER_NAMES = {"全部", "已分离人声", "已分离不插电", "已分离混音台", "已全部分离"};
    private int viewState = 0;      /* 0=本地音乐 1=最近播放 2=已分离 3=AI换声 */
    private java.util.List<Song> viewBase = new java.util.ArrayList<>();  /* 当前视图基础列表：搜索只在其中过滤 */
    private CoverPanel bottomCover;
    /* 沉浸式大播放页：内置切换，非弹窗 */
    private JComponent immersivePanel, normalTop, normalCenter, normalBottom;
    private boolean immersive = false;
    private JMenuBar menuBar;              /* 4.0.1：菜单栏引用 */
    private JPanel menuBarContainer;       /* 4.0.1：可折叠菜单栏容器（默认高度 0，悬停顶部浮现） */
    private JPanel topWrap;                /* 4.0.1：顶部容器 = 可折叠菜单栏 + 原工具栏 */
    private boolean menuBarShown = false;  /* 菜单栏当前是否展开 */
    private CoverPanel npCover;
    private JLabel npTitle;
    private javax.swing.JList<LrcLine> npLrcList;
    private DefaultListModel<LrcLine> npLrcModel;
    private JLabel npLrcNow, npLrcNext, npLrcTrans;
    private NpScrollLrc npKtvLrc;              /* 大播放页滚动歌词（含 KTV 逐句评分） */
    /* 4.0.1：大播放页壁纸 + 频谱开关 */
    private java.awt.Image npWallpaper;                  /* 自定义壁纸（null=默认暗色渐变） */
    private String npWallpaperPathStr = "";              /* 壁纸文件路径（持久化用） */
    /* 4.1.4：主界面壁纸 */
    private BackgroundPanel bgPanel;                     /* 主界面根背景面板（支持换肤壁纸） */
    private String mainWallpaperPath = "";               /* 主界面壁纸路径（持久化） */
    private boolean npSpecOn = true;                     /* 大播放页频谱跳动条显示开关 */
    private JButton npWallBtn, npSpecBtn;                /* 壁纸/频谱按钮（选中态高亮） */
    /* 4.0.1：大播放页模式按钮行隐藏（AI人声/不插电/KTV/伴唱…），隐藏后播放控制自动居中；4.1.2 起默认隐藏（启动即简洁模式） */
    private boolean npModeRowHidden = true;
    private JComponent npSep;                            /* 播放控制与模式按钮之间的分隔线 */
    private JButton npHideBtn;                           /* 隐藏/模式 切换按钮 */
    private RoundedButton npStudioBtn;                   /* 4.0.1 beta-①：录音棚入口（跟 KTV 模式一起，随隐藏收放） */
    private final java.util.List<String> transLines = new java.util.ArrayList<>();
    private RoundIconButton npPlayBtn;
    private RoundedButton npVocalBtn, npInstBtn, npKaraBtn;

    /* 进度条（千分比，可拖动 seek）— 与律动合一的组件内部维护 */
    private volatile int progressValue = 0;      /* 0-1000，tick 更新 */
    private boolean draggingProgress = false;
    private JButton btnPlayRef;

    /* 歌词（仅桌面歌词展示；主窗口不渲染歌词面板） */
    private DefaultListModel<LrcLine> lrcModel = new DefaultListModel<>();
    private JLabel lrcTitle = new JLabel("歌词");

    /** 设置歌词标题：超长歌名自动省略号截断，不遮右侧「声纹/搜歌词」按钮；悬停可看全名 */
    private void setLrcTitle(String t) {
        JLabel lab = lrcTitle;
        java.awt.FontMetrics fm = lab.getFontMetrics(lab.getFont());
        int maxW = 172;   /* 右侧面板宽度 - 按钮组(约110) - 边距 */
        if (fm.stringWidth(t) <= maxW) { lab.setText(t); return; }
        String s = t;
        while (s.length() > 2 && fm.stringWidth(s + "…") > maxW) s = s.substring(0, s.length() - 1);
        lab.setText(s + "…");
        lab.setToolTipText(t);
    }
    private SideLrcPanel sideLrcPanel;   /* 右侧歌词：自绘平滑滚动组件（无 JList 重绘闪烁） */
    private String lyricFetchKey = "";          /* 已尝试过联网抓取的关键字（避免重复抓） */
    private volatile int lrcCurIdx = -1;        /* 逐字高亮：当前行下标 */
    private boolean translatingLyric = false;   /* 歌词翻译进行中（防重入死循环） */
    private long lrcSmoothPos = 0;              /* 预留（EMA 已移除，保留字段避免误用） */
    private int lastTickSt = -99;               /* 上次引擎状态（日志诊断） */
    private int lastLogIdx = -99;               /* 上次歌词行（日志诊断） */
    private int lastNpLrcLogIdx = -99;          /* 上次大播放页歌词诊断 */
    private long lastHeartbeat = -1;            /* 上次位置心跳（日志诊断） */
    private long lastPaintLog = 0;              /* 上次渲染日志（日志诊断） */

    /** 歌词/引擎状态诊断日志（排查"高亮跳变"用，写 D:\EchoRealm\lyric_debug.log） */
    private void lrcLog(String msg) {
        try (java.io.Writer w = new java.io.BufferedWriter(
                new java.io.FileWriter(USER_DIR + "\\lyric_debug.log", true))) {
            w.write(System.currentTimeMillis() % 100000 + "ms | " + msg + "\n");
        } catch (Exception ignored) {}
    }
    private volatile double lrcChars = -1;      /* 逐字进度（支持小数，过渡字渐变） */
    private volatile int lyricOffsetMs = 0;    /* 歌词偏移：正值=整体延后（治"歌词偏快"），毫秒 */

    /* 均衡器 */
    private JSlider[] eqSliders = new JSlider[10];
    private RoundedButton qualityBtn;               /* 音质选择按钮（标准/HQ/SQ/HiFi） */
    private int qualityIndex = 3;                   /* 默认 HiFi（平直直通，不改变原听感） */
    private final int[] qualityEQ = new int[10];     /* 当前音质补偿曲线（与手动 EQ 叠加生效，不覆盖） */
    private boolean qualityAuto = true;             /* 音质自动跟随：切歌时自动匹配该歌曲音质档位（右键音质按钮开关） */
    private boolean dynEqOn = true;                  /* 动态音质均衡（Bose Active EQ 路线）：音量越小自动补低频/高频，小音量听感依然均衡 */
    private final int[] dynEq = new int[10];        /* 当前动态均衡补偿值（并入 qualityEQ 层生效，不额外占叠加层） */

    /* 频谱动画 */
    private static final int SPECTRUM_BANDS = 16;
    private final float[] specData = new float[SPECTRUM_BANDS];
    private final float[] specBuf = new float[SPECTRUM_BANDS];
    private final float[] peakData = new float[SPECTRUM_BANDS];
    private ProgressWavePanel midBox;      /* 底部中央：进度条+律动合一组件 */
    private boolean lastMidPlaying = false;   /* 4.0.1 防闪烁：进度条重绘脏标记 */
    private int lastMidPv = -1;

    /* 位置插值缓存：让歌词滚动连续不卡 */
    private long lastRawPos = -1;
    private long lastRawTime = 0;

    /** 时间插值：C引擎 position 更新间隔大，用系统时间补间让歌词连续滑动 */
    private long interpolatePosition(long rawPos) {
        long now = System.currentTimeMillis();
        if (lastRawPos < 0 || rawPos != lastRawPos) {
            lastRawPos = rawPos;
            lastRawTime = now;
            return rawPos;
        }
        long elapsed = now - lastRawTime;
        return lastRawPos + elapsed;
    }

    /* 桌面歌词 60fps 独立刷新（16ms）：滚动丝滑不依赖频谱定时器 */
    private final javax.swing.Timer deskTimer = new javax.swing.Timer(10, e -> {
        if (lyricOverlay == null || !lyricOverlay.isOn()) return;
        if (!AudioEngine.AVAILABLE || AudioEngine.getState() != 1) return;
        if (lrcModel.size() == 0 || lrcCurIdx < 0) return;
        long rawPos = AudioEngine.getPosition();
        long interpolatedPos = interpolatePosition(rawPos);
        long p2 = interpolatedPos - lyricOffsetMs;
        double ch = karaokeChars(p2, lrcCurIdx);
        lyricOverlay.update(lrcCurIdx, lineProgress(p2, lrcCurIdx), ch);
    });

    private final javax.swing.Timer specTimer = new javax.swing.Timer(33, e -> {
        boolean nowPlaying = AudioEngine.AVAILABLE && AudioEngine.getState() == 1;
        if (nowPlaying) {
            AudioEngine.getSpectrumInto(specBuf, SPECTRUM_BANDS);
            System.arraycopy(specBuf, 0, specData, 0, SPECTRUM_BANDS);
            /* 4.0.1 进度条平滑：33ms 同步播放位置（原 500ms tick 步进会像"图标跳动"） */
            long sd = AudioEngine.getDuration();
            if (sd > 0 && !draggingProgress) {
                progressValue = (int) (AudioEngine.getPosition() * 1000L / sd);
            }
        } else {
            Arrays.fill(specData, 0f);
        }
        for (int i = 0; i < SPECTRUM_BANDS; i++) {
            if (specData[i] > peakData[i]) peakData[i] = specData[i];
            else peakData[i] *= 0.93f;
            if (peakData[i] < 0.02f) peakData[i] = 0f;
        }
        /* 4.0.1 防闪烁：未播放时进度条/时间静止，不再 33ms 强制重绘（透明组件高频重绘
         * 会连累半透明底部栏整条合成刷新，导致歌名/歌手/按钮一起闪） */
        if (midBox != null && (nowPlaying != lastMidPlaying || (nowPlaying && progressValue != lastMidPv))) {
            midBox.repaint();
        }
        lastMidPlaying = nowPlaying;
        lastMidPv = progressValue;
        /* 右侧歌词滚动由 SideLrcPanel 内部动画驱动，无需在此干预 */
    });

    private List<Song> songs = new ArrayList<>();
    private int hoverRow = -1;   /* 表格悬停行（UI hover 高亮） */
    private int currentIndex = -1;
    private boolean manualStop = false;
    /** 最近一次播放/转码是否失败：失败时暂停自动切歌，避免坏文件导致列表被快速跳过 */
    private boolean playFailed = false;
    /** st=0 首次出现时间（防抖：避免切换间隙短暂 st=0 被误判播完连续跳歌） */
    private long st0Since = 0;
    /** modeSwitching 置位时刻，用于超时自愈（防止引擎播放失败时永远卡在“切换中”） */
    private long modeSwitchStart = 0;
    private long pendingSeekMs = -1;
    private long lastSaveTick = 0;
    private Timer timer;

    /* ---- 播放模式（顺序/单曲循环/随机） ---- */
    enum PlayMode { SEQUENCE, REPEAT_ONE, SHUFFLE }
    private PlayMode playMode = PlayMode.SEQUENCE;
    private JButton modeBtn;
    private final Random rand = new Random();
    private volatile boolean transcoding = false;   /* 切歌转码中：阻止 tick 误判“停止”而重复跳歌 */
    private volatile int playGen = 0;   /* 4.0.1：切歌世代号——快速连点下一曲时，丢弃过期异步播放结果（转码/变调/混音），防止界面与声音错位 */
    private int vocalBoostPct = 50;     /* 人声/伴奏平衡度 0=纯伴奏 50=平衡原声 100=纯人声（音效台滑杆，跨歌记忆，重启恢复） */
    private volatile int vocalBoostGen = 0;   /* 混音产物代次——滑杆连续调整时丢弃过期生成结果 */
    private javax.swing.Timer vocalBoostTimer = null;   /* 平衡推子松手防抖 */

    /* ---- 均衡器预设（一键切：人声/低音/高音/流行/摇滚/古典/平直/重低音/环绕/杜比/DJ/混响/人声清晰） ---- */
    private static final String[] EQ_PRESET_NAMES = {"人声", "低音", "高音", "流行", "摇滚", "古典", "平直", "重低音", "环绕", "杜比", "DJ", "混响", "人声清晰", "中国风", "伴唱", "黑胶", "磁带", "电子管", "虚拟环绕"};
    private static final int[][] EQ_PRESETS = {
            { 0,  0,  1,  3,  5,  6,  5,  3,  1,  0},   /* 人声增强：中频 500-2k 突出 */
            { 8,  7,  5,  3,  0, -1, -1,  0,  0,  0},   /* 低音增强 */
            { 0,  0, -1,  0,  0,  1,  3,  4,  6,  7},   /* 高音增强 */
            {-1,  0,  1,  3,  3,  2,  1,  0,  1,  2},   /* 流行 */
            { 5,  4,  3,  1, -1, -2, -1,  2,  4,  5},   /* 摇滚 */
            { 2,  1,  1,  0,  0,  0,  1,  1,  2,  3},   /* 古典 */
            { 0,  0,  0,  0,  0,  0,  0,  0,  0,  0},   /* 平直 */
            {10,  9,  7,  5,  2,  0, -2, -3, -3, -3},   /* 重低音：低频强力提升（高频压制防削波） */
            {-2, -1,  0,  1,  2,  3,  3,  2,  1,  0},   /* 环绕：低频略减拉开空间，中高频提升增强声场感 + C 引擎声场展宽 */
            { 8,  7,  5,  3,  1,  0,  1,  2,  3,  3},   /* 杜比风格：重低音 + 环绕 + 高频细腻 */
            {10,  9,  7,  4, -1, -3, -1,  2,  5,  8},   /* DJ 舞曲：超重低音 + 高频打点，中频压低（V 型） */
            { 0,  0,  1,  2,  2,  1,  1,  0,  0, -1},   /* 混响：中频微提营造温暖、高频略柔 + C 引擎混响 */
            { 0,  0,  1,  3,  5,  7,  6,  4,  2,  1},   /* 人声清晰：中频突出 + C 引擎人声增强 */
            { 0,  0,  0,  1,  2,  4,  5,  5,  4,  3},   /* 中国风：中高频明亮（笛/筝泛音）+ 高频清脆，低频克制 */
            { 2,  1,  0, -2, -3, -3, -2,  0,  1,  2},    /* 伴唱：人声频段 500-2k 压低（配合 C 引擎 L-R 相位抵消消人声留伴奏） */
            { 4,  3,  2,  1,  1,  0,  0, -1, -2, -3},     /* 黑胶：低频暖提、中频平、高频渐降（配合 C 引擎黑胶模拟） */
            { 3,  2,  1,  0,  0,  0,  0, -1, -2, -3},     /* 磁带：低频微提、高频柔化（配合 C 引擎磁带模拟） */
            { 2,  2,  2,  1,  0, -1, -1,  0,  1,  1},      /* 电子管：中频突出、两端柔和（配合 C 引擎电子管模拟） */
            {-3, -2, -1,  0,  1,  2,  2,  1,  0, -1}       /* 虚拟环绕：低频略减拉开空间、中高频提升增强声场 + C 引擎 HRTF 双耳化 */
    };
    /* 各预设对应的 C 引擎音效模式（index 与 EQ_PRESETS 对应）：0 关，2 环绕，4 人声增强，5 混响，6 杜比 */
    private static final int[] EQ_PRESET_EFFECTS = {0,0,0,0,0,0,0,0,2,6,2,5,4,5,7,8,9,10,11}; /* 中国风配混响；伴唱配去伴奏(7)；黑胶/磁带/电子管/虚拟环绕配对应模拟(8/9/10/11) */

    /* ---- 音质档位（标准 / HQ / SQ / HiFi）----
     * 本地文件音质其实是固定的，这里用不同的听感补偿曲线让档位听得出来：
     *   HiFi  = 无损直通，EQ 全平直（适合 FLAC/APE/WAV，原汁原味）
     *   SQ    = 超清，轻高频补偿（适合码率较高的文件，听感更亮）
     *   HQ    = 高品质，中高频补偿（适合 320k mp3，弥补压缩损失）
     *   标准  = 重补偿（适合 128k 标准 mp3，高频损失大，拉回清晰度）
     * 顺序就是循环顺序：标准 → HQ → SQ → HiFi */
    private static final String[] QUALITY_NAMES = {"标准", "HQ", "SQ", "HiFi", "臻境"};
    private static final int[][] QUALITY_EQ = {
            { 3,  3,  2,  2,  1,  1,  1,  2,  3,  4},   /* 标准：重补偿（128k mp3） */
            { 2,  2,  1,  1,  0,  0,  0,  1,  2,  3},   /* HQ：中补偿（320k mp3） */
            { 1,  1,  1,  0,  0,  0,  0,  1,  1,  2},   /* SQ：轻补偿（高码率） */
            { 0,  0,  0,  0,  0,  0,  0,  0,  0,  0},   /* HiFi：平直直通（无损） */
            { 0,  0,  0,  0,  0,  0,  0,  0,  0,  0}    /* 臻境：纯 DSP 引擎加工（高频重建+瞬态恢复），不再叠 EQ 曲线 */
    };
    private static final String QUALITY_KEY = "quality";

    public static void main(String[] args) {
        /* 4.1：用户数据目录统一走 %APPDATA%\EchoRealm。进程工作目录切到 DATA_DIR，
         * 原来以 user.dir 相对路径落盘的数据（编曲台工程 / 录音 / 样本 / 配置等）跟着进去，程序目录保持只读。 */
        System.setProperty("user.dir", AppPaths.DATA_DIR);
        /* 4.1.1 环境自检：启动记一行，排查 AI/扫描问题先看 debug.log 这一行 */
        debugLog("环境: APP=" + BASE_DIR + " | DATA=" + USER_DIR + " | python=" + PYTHON
                + " | chordPy=" + CHORD_PY + " | rvcPy=" + RVC_PY + " | ffmpeg=" + FFMPEG
                + " | ai=" + AI_BASE + (new File(AI_COVERS).isFile() ? "(就绪)" : "(缺 ai_covers.py)"));
        /* 高 DPI 感知：高分屏/系统缩放下字体不糊不小 */
        System.setProperty("sun.java2d.uiScale.enabled", "true");
        System.setProperty("sun.java2d.dpiaware", "true");
        /* 关闭 Java2D D3D 加速：避免字形缓存冷启动导致中文渲染成方块（分离完成提示等首帧），UI 简单无性能损失 */
        System.setProperty("sun.java2d.d3d", "false");
        /* V4.0 根治：全局禁用 Windows XPStyle。系统外观会把表头/弹出菜单这些控件劫持成白底，
         * renderer 和 setBackground 全部失效（弹出菜单之前靠强制 Basic 绕过，表头是同一个根源）；
         * 本软件控件基本都是自绘/自定义 UI，禁用后没有副作用，但必须在 LookAndFeel 初始化之前设好。 */
        System.setProperty("swing.noxp", "true");
        /* 分离成品统一输出根目录：启动即建好 vocals / mix / ai_cover / 作品 子目录（文件名命名规则不变） */
        for (String sub : new String[]{VOCAL_DIR, MIX_DIR, AI_OUT_DIR, MIX_DIR + "\\作品"}) {
            new java.io.File(sub).mkdirs();
        }
        /* 3.0 关键修复：Windows LAF 的弹出菜单被 XPStyle 劫持成白色空白（深色模式下白底白字看不见）。
         * 全局把 PopupMenu/Menu/Item 这一溜 UI 强制换成 Basic 实现，深色样式才受控制。 */
        UIManager.put("PopupMenuUI", "javax.swing.plaf.basic.BasicPopupMenuUI");
        UIManager.put("MenuUI", "javax.swing.plaf.basic.BasicMenuUI");
        UIManager.put("MenuItemUI", "javax.swing.plaf.basic.BasicMenuItemUI");
        UIManager.put("CheckBoxMenuItemUI", "javax.swing.plaf.basic.BasicCheckBoxMenuItemUI");
        UIManager.put("RadioButtonMenuItemUI", "javax.swing.plaf.basic.BasicRadioButtonMenuItemUI");
        UIManager.put("MenuBarUI", "javax.swing.plaf.basic.BasicMenuBarUI");
        UIManager.put("PopupMenu.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("MenuItem.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("PopupMenu.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        UIManager.put("MenuItem.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        /* 2.1 优化·崩溃兜底：任何线程未捕获异常 → 写 crash.log + 尽量保存状态，不静默消失 */
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            try {
                java.io.File logF = new java.io.File(USER_DIR, "crash.log");
                try (java.io.PrintWriter w = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(new java.io.FileOutputStream(logF, true),
                                java.nio.charset.StandardCharsets.UTF_8))) {
                    w.println("=== " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date())
                            + " [" + t.getName() + "] ===");
                    ex.printStackTrace(w);
                }
            } catch (Exception ignored) {}
            try { if (APP != null) APP.saveState(); } catch (Throwable ignored) {}
        });
        /* 单实例锁：重复启动只提示一声就退出，不再另开进程抢声卡。
         * 锁文件固定在用户数据目录（%APPDATA%\EchoRealm），程序目录只读也能用，多实例也互斥。 */
        java.nio.channels.FileChannel lockChannel = null;
        try {
            java.io.File lockFile = new java.io.File(MusicPlayerApp.USER_DIR, ".singleton.lock");
            lockChannel = java.nio.channels.FileChannel.open(lockFile.toPath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            if (lockChannel.tryLock() == null) {
                System.out.println("播放器已在运行");
                lockChannel.close();
                return;
            }
        } catch (Exception e) {
            /* 拿不到锁（文件占用/权限）同样视为已有实例，避免双开 */
            System.out.println("播放器已在运行(单实例锁不可用)");
            if (lockChannel != null) { try { lockChannel.close(); } catch (Exception ignored) {} }
            return;
        }
        final java.nio.channels.FileChannel singleLock = lockChannel;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { if (singleLock != null) singleLock.close(); } catch (Exception ignored) {}
        }));
        /* 本地 SQLite 曲库：后台初始化（失败自动降级，不影响播放与 UI 启动） */
        new Thread(MusicPlayerDB::init, "db-init").start();
        SwingUtilities.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
            catch (Exception ignored) {}
            new MusicPlayerApp().show();
        });
    }

    /* ================= UI 构建 ================= */

    void show() {
        APP = this;
        /* 3.0：默认浅色（聆境绿白底）；config 中 theme/dark 可在 restoreState 覆盖（用户切过主题则记住） */
        Theme.setDark(false);
        Theme.setTheme(0);
        frame = new JFrame("聆境 EchoRealm 4.2");
        /* 4.0.1：整体界面半透明（系统支持才生效，否则纯不透明） */
        try {
            if (java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .isWindowTranslucencySupported(java.awt.GraphicsDevice.WindowTranslucency.TRANSLUCENT)) {
                frame.setOpacity(0.86f);
            }
        } catch (Exception ignored) {}
        applyGlobalLaF();   /* V4.0 M1：启动即把系统控件颜色收敛到设计系统 */
        /* 关闭窗口（×）：先停音、保存记忆，再真正退出进程 */
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                /* 关闭前弹圆角确认窗，避免误点×直接退出 */
                if (showExitConfirm()) exitApp();
            }
        });
        frame.setSize(1280, 780);
        frame.setMinimumSize(new Dimension(1040, 580));
        frame.setLocationRelativeTo(null);
        bgPanel = new BackgroundPanel();   /* 渐变氛围背景 + 主界面壁纸 */
        frame.setContentPane(bgPanel);
        frame.setLayout(new BorderLayout(0, 0));
        menuBar = buildMenuBar();   /* 3.0：专业菜单栏（文件/播放/视图/主题/帮助）——不再挂 frame，走悬停折叠容器 */
        try {
            Image big = null;
            File iconFile = new File(BASE_DIR + "\\icon.png");
            if (iconFile.exists()) big = ImageIO.read(iconFile);
            if (big == null) {   /* 兜底：jar 内嵌 /icon.png（换目录启动也有图标） */
                java.net.URL res = MusicPlayerApp.class.getResource("/icon.png");
                if (res != null) big = ImageIO.read(res);
            }
            if (big != null) {
                java.util.List<Image> icons = new java.util.ArrayList<Image>();
                icons.add(big);
                for (int s : new int[]{16, 24, 32, 48, 64, 128}) {
                    icons.add(big.getScaledInstance(s, s, Image.SCALE_SMOOTH));
                }
                frame.setIconImages(icons);   /* 多尺寸图标：任务栏/窗口标题栏自动选清晰档 */
            }
        } catch (Exception ignored) {}

        normalTop = buildTopBar();
        normalCenter = buildCenter();
        normalBottom = buildBottom();
        /* 4.0.1：菜单栏折叠容器（默认隐藏）+ 顶部容器，鼠标悬停窗口顶部时展开 */
        menuBarContainer = new JPanel(new BorderLayout());
        menuBarContainer.setOpaque(false);
        menuBarContainer.add(menuBar, BorderLayout.CENTER);
        menuBarContainer.setPreferredSize(new Dimension(0, 0));
        topWrap = new JPanel(new BorderLayout());
        topWrap.setOpaque(false);
        topWrap.add(menuBarContainer, BorderLayout.NORTH);
        topWrap.add(normalTop, BorderLayout.CENTER);
        frame.add(topWrap, BorderLayout.NORTH);
        frame.add(normalCenter, BorderLayout.CENTER);
        frame.add(normalBottom, BorderLayout.SOUTH);
        specTimer.start();   /* 频谱动画开始刷新 */
        deskTimer.start();   /* 桌面歌词 60fps 刷新 */
        startCacheCleaner(); /* 后台清理过期缓存（转码 + 封面） */
        loadMetaCache();     /* D6：加载 BPM/调性持久化缓存（重启不丢） */
        if (songTableModel != null) songTableModel.fireTableDataChanged();   /* BPM/调性列立即显示已缓存数据 */

        /* 关闭时保存播放记忆 */
        Runtime.getRuntime().addShutdownHook(new Thread(this::saveState));
        frame.setVisible(true);

        showStartPage();   /* 4.0 全局小1：启动页（最近工程/新建/导入，进入主界面即关） */

        bindHotkeys();
        setupFileDrop();
        setupTray();

        /* V4.0：迷你窗不再自动弹出（v3.13.1 曾经：最小化就自动弹迷你条）。
         * 默认不出现，点工具栏「迷你」按钮时才打开。 */
        frame.addWindowStateListener(e -> { /* 最小化只退任务栏，不再自动弹迷你窗 */ });

        timer = new Timer(500, e -> tick());
        timer.start();

        /* 4.0.1：悬停菜单栏 —— 平时隐藏，鼠标移到窗口顶部 46px 内**持续悬停 3 秒**才展开（防误触），移开立即收起 */
        final long[] menuHoverSince = {-1L};
        new javax.swing.Timer(120, e -> {
            try {
                java.awt.Point mp = java.awt.MouseInfo.getPointerInfo().getLocation();
                java.awt.Point fp = frame.getLocationOnScreen();
                boolean inTop = mp.x >= fp.x && mp.x <= fp.x + frame.getWidth()
                        && mp.y >= fp.y && mp.y <= fp.y + 46;
                if (inTop) {
                    if (menuHoverSince[0] < 0) menuHoverSince[0] = System.currentTimeMillis();
                    else if (System.currentTimeMillis() - menuHoverSince[0] >= 3000) showMenuBar();
                } else {
                    menuHoverSince[0] = -1L;
                    hideMenuBar();
                }
            } catch (Throwable ignored) {}
        }).start();

        /* 启动：加载上次音乐库并恢复播放 */
        File pf = new File(PLAYLIST);
        if (pf.exists()) loadPlaylist(pf);
        loadFavorites();   /* 2.1 功能④：加载我的收藏 */
        restoreState();
        /* 4.0.1 加强记忆：定时自动保存（30s 一次）——崩溃/强杀也不丢播放位置等状态 */
        new javax.swing.Timer(30000, e -> { try { saveState(); } catch (Throwable ignored) {} }).start();
        /* 关键：restoreState 可能把主题从「show() 构建时的深色」切回 config 里的浅色/其它主题，
         * 这时外壳面板还拿着构建时的旧 Color 对象 → 外壳深、表格白（渲染器动态读新色）撕裂。
         * 必须整树按最终主题刷新一次，让所有组件颜色统一。 */
        refreshThemeAll(frame.getContentPane());
        /* 4.0.1：每次启动随机播一首歌（歌库非空时），不再手动点歌 */
        if (!songs.isEmpty()) {
            final int r = new java.util.Random().nextInt(songs.size());
            javax.swing.SwingUtilities.invokeLater(() -> { if (r < songs.size()) playAt(r); });
        }
        /* restoreState 之后按最终主题刷新弹出菜单色（深浅切换后颜色跟随） */
        UIManager.put("PopupMenu.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("MenuItem.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("PopupMenu.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        UIManager.put("MenuItem.foreground", Theme.col(0x3A4048, 0xE6ECF2));
    }

    /* ================= 3.0 专业菜单栏 ================= */
    /** 顶部专业菜单栏：文件 / 播放 / 视图 / 主题 / 帮助（深色 DAW 观感，跟随主题） */
    private JMenuBar buildMenuBar() {
        Color bg    = Theme.col(0xF1F5F2, 0x13161B);   /* 菜单栏底 */
        Color fg    = Theme.col(0x3A4048, 0xE6ECF2);   /* 菜单文字 */
        Color popBg = Theme.col(0xFFFFFF, 0x1E242E);   /* 弹出菜单底 */
        Color selBg = Theme.col(0xE8F3EE, 0x1F3A2E);   /* 选中/悬停底（淡主色，低调） */
        Color selFg = Theme.col(0x0E7A45, 0xFFFFFF);
        /* UIResource 级覆盖：Windows LAF 默认黑字在深色菜单上看不见（点不到就感觉「消失」），
         * 必须用 UIManager.put 而不是组件 setForeground（组件普通色会被 LAF 的 UIResource 无视）。 */
        UIManager.put("Menu.foreground", fg);
        UIManager.put("Menu.background", bg);
        UIManager.put("MenuItem.foreground", fg);
        UIManager.put("MenuItem.background", popBg);
        UIManager.put("MenuItem.selectionBackground", selBg);
        UIManager.put("MenuItem.selectionForeground", selFg);
        UIManager.put("Menu.selectionBackground", selBg);
        UIManager.put("Menu.selectionForeground", selFg);
        UIManager.put("MenuItem.acceleratorForeground", Theme.col(0x8A93A5, 0x9AA6B5));
        UIManager.put("MenuItem.acceleratorSelectionForeground", Theme.col(0x0E7A45, 0xFFFFFF));
        /* 3.0：ToolTip 跟随主题（Windows 默认白底黄框提示在深色界面"悬停就冒白"） */
        UIManager.put("ToolTip.background", Theme.col(0xFFFFFF, 0x20262F));
        UIManager.put("ToolTip.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        UIManager.put("ToolTip.border", BorderFactory.createLineBorder(Theme.col(0xE0E4EA, 0x39424E)));

        JMenuBar bar = new JMenuBar();
        bar.setOpaque(true);
        bar.setBackground(bg);
        bar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.col(0xE0E4EA, 0x2A313B)));
        bar.setPreferredSize(new Dimension(0, 34));
        bar.setUI(new javax.swing.plaf.basic.BasicMenuBarUI());

        /* ---- 文件 ---- */
        JMenu mFile = new JMenu("文件");
        JMenuItem iOpen = new JMenuItem("选择音乐文件夹");
        iOpen.setAccelerator(KeyStroke.getKeyStroke("ctrl O"));
        iOpen.addActionListener(e -> chooseFolder());
        JMenuItem iExit = new JMenuItem("退出");
        iExit.setAccelerator(KeyStroke.getKeyStroke("alt F4"));
        iExit.addActionListener(e -> exitApp());
        mFile.add(iOpen);
        /* 4.0.2：外站下载的多歌手合唱常把 & 写成 \u0026 没还原 → 名字满屏「uu0026」，
         * 这里一键把标签和文件名一起洗干净（会重命名文件，弹窗确认后才动） */
        JMenuItem iFixName = new JMenuItem("修复 uu0026 乱名");
        iFixName.setToolTipText("多歌手合唱从外站下载后，文件名/标签里会残留「u0026」乱码；点这里还原成「、」，标签和文件名一起改");
        iFixName.addActionListener(e -> fixUuBrokenNames());
        mFile.add(iFixName);
        mFile.addSeparator();
        mFile.add(iExit);

        /* ---- 播放 ---- */
        JMenu mPlay = new JMenu("播放");
        ButtonGroup modeGroup = new ButtonGroup();
        String[] modeNames = {"列表顺序", "单曲循环", "随机播放"};
        PlayMode[] modes = {PlayMode.SEQUENCE, PlayMode.REPEAT_ONE, PlayMode.SHUFFLE};
        for (int i = 0; i < modes.length; i++) {
            final PlayMode pm = modes[i];
            final String nm = modeNames[i];
            JRadioButtonMenuItem mi = new JRadioButtonMenuItem(nm, playMode == pm);
            mi.addActionListener(e -> {
                playMode = pm;
                if (modeBtn != null) modeBtn.setText(modeLabel());
                saveState();
                if (statusLabel != null) statusLabel.setText("播放模式：" + nm);
            });
            modeGroup.add(mi);
            mPlay.add(mi);
        }
        mPlay.addSeparator();
        JCheckBoxMenuItem miLrc = new JCheckBoxMenuItem("桌面歌词", lyricOverlay != null && lyricOverlay.isOn());
        miLrc.addActionListener(e -> {
            if (lyricOverlay == null) lyricOverlay = new LyricOverlay();
            lyricOverlay.toggle();
            miLrc.setSelected(lyricOverlay.isOn());
            if (lyricBtn != null) {
                lyricBtn.setText(lyricOverlay.isOn() ? "歌词已开" : "桌面歌词");
                lyricBtn.setForeground(lyricOverlay.isOn() ? C_ACCENT : C_TEXT);
            }
            if (lyricOverlay.isOn()) syncLyrics(AudioEngine.AVAILABLE ? AudioEngine.getPosition() : 0);
            saveState();
        });
        JCheckBoxMenuItem miPin = new JCheckBoxMenuItem("窗口置顶", frame != null && frame.isAlwaysOnTop());
        miPin.addActionListener(e -> {
            boolean topNow = frame != null && !frame.isAlwaysOnTop();
            if (frame != null) frame.setAlwaysOnTop(topNow);
            miPin.setSelected(topNow);
            if (pinBtn != null) {
                pinBtn.setText(topNow ? "已置顶" : "置顶");
                pinBtn.setForeground(topNow ? C_ACCENT : C_TEXT);
            }
            if (topNow && miniVisible && miniWin != null) {
                miniVisible = false;
                miniWin.setVisible(false);
                if (miniBtn != null) miniBtn.setText("迷你");
            }
            if (statusLabel != null) statusLabel.setText(topNow ? "窗口已置顶" : "已取消置顶");
        });
        mPlay.add(miLrc);
        mPlay.add(miPin);

        /* ---- 视图 ---- */
        JMenu mView = new JMenu("视图");
        JMenuItem iComposer = new JMenuItem("编曲台");
        iComposer.setAccelerator(KeyStroke.getKeyStroke("ctrl E"));
        iComposer.addActionListener(e -> openComposer());
        JMenuItem iMini = new JMenuItem("迷你悬浮窗");
        iMini.addActionListener(e -> toggleMiniPlayer());
        JMenuItem iImmersive = new JMenuItem("沉浸式播放页");
        iImmersive.setVisible(true);   /* 4.0.1：大播放页入口恢复（新增壁纸/频谱开关功能） */
        iImmersive.addActionListener(e -> toggleImmersive());
        mView.add(iComposer);
        mView.add(iMini);
        mView.add(iImmersive);

        /* ---- 主题 ---- */
        JMenu mTheme = new JMenu("主题");
        ButtonGroup themeGroup = new ButtonGroup();
        for (int i = 0; i < Theme.THEME_NAMES.length; i++) {
            final int idx = i;
            JRadioButtonMenuItem mi = new JRadioButtonMenuItem(Theme.THEME_NAMES[i], i == Theme.themeIndex);
            mi.addActionListener(e -> {
                Theme.setTheme(idx);
                refreshThemeAll(frame.getContentPane());
                saveState();
                if (statusLabel != null)
                    statusLabel.setText("皮肤已切换：" + Theme.THEME_NAMES[idx] + (Theme.dark ? "（深色）" : "（浅色）"));
            });
            themeGroup.add(mi);
            mTheme.add(mi);
        }
        mTheme.addSeparator();
        JCheckBoxMenuItem miDark = new JCheckBoxMenuItem("深色模式", Theme.dark);
        miDark.addActionListener(e -> {
            Theme.setDark(!Theme.dark);
            refreshThemeAll(frame.getContentPane());
            saveState();
        });
        mTheme.add(miDark);
        mTheme.addSeparator();
        JMenuItem miWall = new JMenuItem("主界面壁纸…");
        miWall.addActionListener(e -> pickMainWallpaper());
        mTheme.add(miWall);
        JMenuItem miWallClear = new JMenuItem("移除主界面壁纸");
        miWallClear.addActionListener(e -> {
            mainWallpaperPath = "";
            if (bgPanel != null) bgPanel.setWallpaper(null);
            saveState();
            statusLabel.setText("主界面壁纸已移除");
        });
        mTheme.add(miWallClear);

        /* ---- 帮助 ---- */
        JMenu mHelp = new JMenu("帮助");
        JMenuItem iAbout = new JMenuItem("关于聆境");
        iAbout.addActionListener(e -> showAbout());
        mHelp.add(iAbout);
        JMenuItem iLog = new JMenuItem("操作与导出日志");   /* 4.0.1：日志入口从顶栏移到帮助菜单（跟"关于"放一起） */
        iLog.addActionListener(e -> openLogDialog());
        mHelp.add(iLog);
        JMenuItem iPerf = new JMenuItem("性能监控");   /* 4.0.1：性能面板也从顶栏移到帮助菜单 */
        iPerf.addActionListener(e -> openPerfDialog());
        mHelp.add(iPerf);

        /* 统一深色样式 */
        final Font mFont = new Font(Theme.FONT_UI, Font.PLAIN, 14);
        final Color fgF = fg, bgF = bg, popBgF = popBg;
        for (JMenu m : new JMenu[]{mFile, mPlay, mView, mTheme, mHelp}) {
            m.setOpaque(true);
            m.setBackground(bg);
            m.setForeground(fg);
            m.setFont(mFont);
            m.setUI(new javax.swing.plaf.basic.BasicMenuUI());
            JPopupMenu pop = m.getPopupMenu();
            pop.setUI(new javax.swing.plaf.basic.BasicPopupMenuUI());   /* 关键：Windows XPStyle 会强制白底，必须换 Basic */
            pop.setBackground(popBg);
            pop.setBorder(BorderFactory.createLineBorder(Theme.col(0xD8DDE4, 0x343D4A)));
            for (java.awt.Component c : pop.getComponents()) {
                if (c instanceof JMenuItem) {
                    JMenuItem it = (JMenuItem) c;
                    if (it instanceof JCheckBoxMenuItem) it.setUI(new javax.swing.plaf.basic.BasicCheckBoxMenuItemUI());
                    else if (it instanceof JRadioButtonMenuItem) it.setUI(new javax.swing.plaf.basic.BasicRadioButtonMenuItemUI());
                    else it.setUI(new javax.swing.plaf.basic.BasicMenuItemUI());
                    it.setBackground(popBg);
                    it.setForeground(fg);
                    it.setFont(mFont);
                }
            }
            /* 兜底：每次弹出时强制刷回文字/背景色（防 LAF 延迟安装把文字覆盖成黑色） */
            pop.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {
                    for (java.awt.Component c : pop.getComponents()) {
                        if (c instanceof JMenuItem) {
                            JMenuItem it = (JMenuItem) c;
                            it.setForeground(fgF);
                            it.setBackground(popBgF);
                            it.setFont(mFont);
                        }
                    }
                }
                public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {}
                public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) {}
            });
            bar.add(m);
        }
        return bar;
    }

    /** 关于对话框（深色跟随主题） */
    private void showAbout() {
        final JDialog dlg = new JDialog(frame, "关于聆境", true);
        dlg.setLayout(new BorderLayout());
        JPanel body = new JPanel();
        body.setBackground(C_PANEL);
        body.setBorder(new EmptyBorder(24, 32, 24, 32));
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        JLabel t = new JLabel("聆境 EchoRealm 4.2");
        t.setForeground(C_TEXT);
        t.setFont(new Font(Theme.FONT_UI, Font.BOLD, 18));
        t.setAlignmentX(Component.CENTER_ALIGNMENT);
        JLabel s1 = new JLabel("音乐播放 · KTV · 编曲台 · 混音台 · 调音台 · 专业音效台");
        s1.setForeground(C_SUB);
        s1.setFont(new Font(Theme.FONT_UI, Font.PLAIN, 13));
        s1.setAlignmentX(Component.CENTER_ALIGNMENT);
        JLabel s2 = new JLabel("Java + C 音频内核 + Python AI 工具链 · 全新引擎重构 4.0");
        s2.setForeground(C_SUB);
        s2.setFont(new Font(Theme.FONT_UI, Font.PLAIN, 12));
        s2.setAlignmentX(Component.CENTER_ALIGNMENT);
        body.add(t);
        body.add(Box.createVerticalStrut(10));
        body.add(s1);
        body.add(Box.createVerticalStrut(6));
        body.add(s2);
        RoundedButton ok = new RoundedButton("确定", C_ACCENT);
        ok.setAlignmentX(Component.CENTER_ALIGNMENT);
        ok.addActionListener(e -> dlg.dispose());
        body.add(Box.createVerticalStrut(16));
        body.add(ok);
        dlg.add(body, BorderLayout.CENTER);
        dlg.setSize(360, 240);
        dlg.setLocationRelativeTo(frame);
        dlg.setVisible(true);
    }

    /** 圆角退出确认窗：替代原生系统弹窗，主题跟随、绿色主按钮；回车=退出，Esc/✕=取消 */
    private boolean showExitConfirm() {
        final boolean[] ok = { false };
        final JDialog dlg = new JDialog(frame, "", true);
        dlg.setUndecorated(true);
        RoundedCard card = new RoundedCard(C_PANEL);
        card.setLayout(new BorderLayout(0, 12));
        card.setBorder(new EmptyBorder(18, 22, 16, 22));

        /* 标题行：标题 + 关闭 ✕ */
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JLabel title = new JLabel("退出确认");
        title.setForeground(C_TEXT);
        title.setFont(new Font(Theme.FONT_UI, Font.BOLD, 15));
        head.add(title, BorderLayout.WEST);
        JButton x = new RoundedButton("✕", C_PANEL2);
        x.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));
        x.setMargin(new Insets(0, 8, 0, 8));
        x.setForeground(C_SUB);
        x.addActionListener(e -> dlg.dispose());
        head.add(x, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        /* 中部：绿色圆形问号 + 主副文案 */
        JPanel mid = new JPanel(new BorderLayout(16, 0));
        mid.setOpaque(false);
        JPanel icon = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setPaint(new GradientPaint(0, 0, Theme.C_ACCENT, getWidth(), getHeight(), Theme.C_ACCENT2));
                g2.fillOval(0, 0, getWidth() - 1, getHeight() - 1);
                g2.setColor(Color.WHITE);
                g2.setFont(new Font(Theme.FONT_UI, Font.BOLD, 22));
                FontMetrics fm = g2.getFontMetrics();
                String q = "?";
                g2.drawString(q, (getWidth() - fm.stringWidth(q)) / 2,
                        (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                g2.dispose();
            }
        };
        icon.setPreferredSize(new Dimension(48, 48));
        icon.setOpaque(false);
        mid.add(icon, BorderLayout.WEST);

        JPanel text = new JPanel();
        text.setOpaque(false);
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        JLabel main = new JLabel("确定要关闭聆境吗？");
        main.setForeground(C_TEXT);
        main.setFont(new Font(Theme.FONT_UI, Font.BOLD, 15));
        JLabel sub = new JLabel("播放进度与各项设置将自动保存");
        sub.setForeground(C_SUB);
        sub.setFont(new Font(Theme.FONT_UI, Font.PLAIN, 12));
        sub.setBorder(new EmptyBorder(6, 0, 0, 0));
        text.add(main);
        text.add(sub);
        mid.add(text, BorderLayout.CENTER);
        card.add(mid, BorderLayout.CENTER);

        /* 底部：浅色取消 + 绿色退出 */
        JPanel foot = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        foot.setOpaque(false);
        JButton cancel = new RoundedButton("取消", C_PANEL2);
        cancel.setMargin(new Insets(8, 22, 8, 22));
        cancel.addActionListener(e -> dlg.dispose());
        JButton exit = new RoundedButton("退出", C_ACCENT);
        exit.setMargin(new Insets(8, 22, 8, 22));
        exit.addActionListener(e -> { ok[0] = true; dlg.dispose(); });
        foot.add(cancel);
        foot.add(exit);
        card.add(foot, BorderLayout.SOUTH);

        dlg.setContentPane(card);
        dlg.getRootPane().registerKeyboardAction(e -> dlg.dispose(),
                KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dlg.getRootPane().registerKeyboardAction(e -> { ok[0] = true; dlg.dispose(); },
                KeyStroke.getKeyStroke("ENTER"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dlg.pack();
        dlg.setLocationRelativeTo(frame);
        dlg.setVisible(true);
        return ok[0];
    }

    /* --- 顶部栏 --- */
    private JPanel buildTopBar() {
        JPanel top = new JPanel(new BorderLayout(12, 0));
        top.setOpaque(false);
        top.setBorder(new EmptyBorder(14, 16, 10, 16));

        JPanel titleBox = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 2));
        titleBox.setOpaque(false);
        titleBox.add(new LogoBadge());
        JPanel titleStack = new JPanel();
        titleStack.setOpaque(false);
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("聆境");
        title.setFont(new Font("Microsoft YaHei", Font.BOLD, 18));
        title.setForeground(C_TEXT);
        JLabel sub = new JLabel("EchoRealm · 音乐创作空间");
        sub.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        sub.setForeground(C_SUB);
        titleStack.add(title);
        titleStack.add(sub);
        titleBox.add(titleStack);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
        right.setOpaque(true);
        right.setBackground(C_PANEL2);   /* 深色：黑工具条底 */
        right.setBorder(new RoundedLineBorder(new Color(0xDF, 0xE8, 0xE2), new Color(0x2C, 0x2C, 0x30), 16));
        right.setBorder(new javax.swing.border.CompoundBorder(
                new RoundedLineBorder(new Color(0xDF, 0xE8, 0xE2), new Color(0x2C, 0x2C, 0x30), 16),
                new EmptyBorder(2, 10, 2, 10)));
        /* 主 CTA：绿色实心「选择音乐文件夹」（QQ 音乐式导入按钮） */
        JButton btnDir = new RoundedButton("＋ 选择音乐文件夹", C_ACCENT);
        btnDir.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        btnDir.setToolTipText("选择存放音乐的文件夹");
        btnDir.addActionListener(e -> chooseFolder());
        modeBtn = new RoundedButton(modeLabel(), C_ACCENT);   /* 4.0.1：播放模式三态切换（单曲循环/顺序/随机）——绿色圆角方块，放音乐文件夹左边 */
        modeBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        modeBtn.setToolTipText("播放模式：列表顺序 / 单曲循环 / 随机播放（点击循环切换）");
        modeBtn.addActionListener(e -> cycleMode());
        /* 引擎状态：小圆点状态灯（绿色=引擎已加载 / 红色=不可用），不再占一行文字 */
        engineLabel = new JLabel(AudioEngine.AVAILABLE ? "●" : "○");
        engineLabel.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 14));
        engineLabel.setForeground(AudioEngine.AVAILABLE ? C_ACCENT : new Color(0xFF, 0x6B, 0x6B));
        engineLabel.setToolTipText(AudioEngine.AVAILABLE ? "C 音频引擎已加载" : "C 音频引擎不可用");
        engineLabel.setBorder(new EmptyBorder(4, 0, 0, 0));
        pinBtn = new FlatTextButton("置顶", C_TEXT);
        pinBtn.setToolTipText("窗口始终在最前（与迷你悬浮窗互斥）");
        pinBtn.addActionListener(e -> {
            boolean topNow = !frame.isAlwaysOnTop();
            frame.setAlwaysOnTop(topNow);
            pinBtn.setText(topNow ? "已置顶" : "置顶");
            pinBtn.setForeground(topNow ? C_ACCENT : C_TEXT);
            if (topNow && miniVisible) {   /* 互斥：开主窗置顶则收起迷你窗，避免两个置顶互抢 */
                miniVisible = false;
                if (miniWin != null) miniWin.setVisible(false);
                if (miniBtn != null) miniBtn.setText("迷你");
            }
            statusLabel.setText(topNow ? "窗口已置顶（可点击按钮取消）" : "已取消置顶");
        });
        lyricBtn = new FlatTextButton("桌面歌词", C_TEXT);
        lyricBtn.setToolTipText("左键：开关桌面悬浮歌词；右键：弹出歌词偏移调节（治歌词不跟词）");
        lyricBtn.addActionListener(e -> {
            if (lyricOverlay == null) lyricOverlay = new LyricOverlay();
            lyricOverlay.toggle();
            lyricBtn.setText(lyricOverlay.isOn() ? "歌词已开" : "桌面歌词");
            lyricBtn.setForeground(lyricOverlay.isOn() ? C_ACCENT : C_TEXT);
            if (lyricOverlay.isOn()) syncLyrics(AudioEngine.AVAILABLE ? AudioEngine.getPosition() : 0);
            saveState();
        });
        lyricBtn.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                /* 右键桌面歌词按钮 → 弹出歌词偏移调节（2.0 起歌词偏移入口收进这里） */
                if (javax.swing.SwingUtilities.isRightMouseButton(e)) showLrcOffsetDialog(lyricBtn);
            }
        });
        JButton expandBtn = new FlatTextButton("展开", C_TEXT);
        expandBtn.setVisible(true);   /* 4.0.1：大播放页入口恢复（新增壁纸/频谱开关功能） */
        expandBtn.setToolTipText("沉浸式大播放页（大封面 + 大歌词 + 壁纸/频谱开关）");
        expandBtn.addActionListener(e -> toggleImmersive());
        /* 3.0 顶栏精简：模式/歌词/置顶/迷你/皮肤/展开这些入口已经并进顶部菜单栏，只留核心按钮。
         * 编曲台升级成绿色主按钮（专业 DAW 入口，跟「选择音乐文件夹」同级，不再是角落里的小字）。 */
        composeBtn = new RoundedButton("编曲台", Theme.col(0x17171B, 0x0D0D10));   /* 4.0.1：编曲台改黑色（与性能/AI 任务同风格） */
        composeBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        composeBtn.setToolTipText("编曲台：多音轨钢琴卷帘，画音符/选音色/节拍器，作曲后导出 WAV");
        composeBtn.addActionListener(e -> openComposer());
        right.add(engineLabel);
        masterBtn = new RoundedButton("母带", Theme.col(0xE0A84C, 0x9A6A1F));  /* 金色：一键母带（区别于编曲台绿） */
        masterBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        masterBtn.setToolTipText("一键母带：LUFS 响度标准化 + 动态压缩 + 峰值限制，导出前让作品响度/动态对齐专业标准");
        masterBtn.addActionListener(e -> openMasterDialog());
        right.add(masterBtn);
        right.add(composeBtn);   /* 4.0.1：编曲台（黑）移到母带旁边（同为功能类按钮） */
        /* 4.0 引擎小2：性能监控入口已移到帮助菜单（顶栏不再显示） */
        /* 4.0 AI 小1/小2/小5：AI 任务中心 + AI 总开关（黑色圆角，风格统一） */
        JButton aiTaskBtn = new RoundedButton("AI 任务", Theme.col(0x17171B, 0x0D0D10));
        aiTaskBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        aiTaskBtn.setToolTipText("AI 任务中心：排队 / 运行 / 结果一览，支持取消当前任务、清空队列");
        aiTaskBtn.addActionListener(e -> openAiTaskDialog());
        right.add(aiTaskBtn);
        aiToggleBtn = new JToggleButton("AI 开") {
            /* 4.0.1：自绘圆角开关 —— 选中=聆境绿渐变高亮白字，未选中=深灰底绿字 */
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                if (isSelected()) {
                    g2.setPaint(new GradientPaint(0, 0, Theme.C_ACCENT, w, h, Theme.C_ACCENT2));
                    g2.fillRoundRect(0, 0, w - 1, h - 1, 12, 12);
                    setForeground(Color.WHITE);
                } else {
                    g2.setColor(new Color(0x17171B));
                    g2.fillRoundRect(0, 0, w - 1, h - 1, 12, 12);
                    setForeground(C_ACCENT);
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        aiToggleBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        aiToggleBtn.setUI(new javax.swing.plaf.basic.BasicToggleButtonUI());   /* 4.0.1：强制 Basic UI，Windows LAF 选中态会画矩形 XP 背景盖掉圆角 */
        aiToggleBtn.setContentAreaFilled(false);
        aiToggleBtn.setOpaque(false);
        aiToggleBtn.setBorderPainted(false);
        aiToggleBtn.setFocusPainted(false);
        aiToggleBtn.setToolTipText("AI 功能已开启（点击关闭全部 AI 入口）");
        aiToggleBtn.addActionListener(e -> {
            AI_ENABLED = aiToggleBtn.isSelected();
            applyAiEnabled();
            statusLabel.setText(AI_ENABLED ? "AI 总开关：已开启" : "AI 总开关：已关闭（歌库/编曲台 AI 入口全部禁用）");
        });
        right.add(aiToggleBtn);
        right.add(modeBtn);   /* 4.0.1：播放模式切换按钮——「+选择音乐文件夹」的左边 */
        right.add(btnDir);

        top.add(titleBox, BorderLayout.WEST);
        top.add(right, BorderLayout.EAST);
        return top;
    }

    /* ==================== 4.0 引擎小2/小5：系统性能实时监控面板（黑色圆角卡片） ==================== */
    private javax.swing.Timer perfTimer = null;
    private JDialog perfDlg = null;
    private JLabel perfCpu, perfMem, perfEng, perfDev;
    private String lastDevice = null;   /* 4.0 小5：设备变更检测基准 */

    /** 黑色圆角卡片：自绘圆角填充 + 聆境绿描边（性能面板专用，风格统一母带/编曲台） */
    private class RoundedCard extends JPanel {
        private final Color bg;
        RoundedCard(Color bg) { this.bg = bg; setOpaque(false); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(bg);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, Theme.RADIUS_LG, Theme.RADIUS_LG);
            g2.setColor(C_ACCENT);
            g2.setStroke(new BasicStroke(1.4f));
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, Theme.RADIUS_LG, Theme.RADIUS_LG);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    private void openPerfDialog() {
        if (perfDlg != null) { perfDlg.setVisible(true); perfDlg.toFront(); return; }
        perfDlg = new JDialog(frame, "", false);
        perfDlg.setUndecorated(true);
        final RoundedCard card = new RoundedCard(new Color(0xF4F6F5));   /* 4.0.1：性能窗口浅色化 */
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));

        /* 标题行：引擎性能监控 + 关闭按钮 */
        JPanel head = new JPanel(new BorderLayout(4, 0));
        head.setOpaque(false);
        JLabel t = new JLabel("引擎性能监控");
        t.setForeground(new Color(0x2A3244));
        t.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.add(t, BorderLayout.WEST);
        JButton x = new RoundedButton("✕", Theme.col(0xE8ECEA, 0x2A3244));   /* 4.0.1：圆角 */
        x.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));   /* 4.0.1：雅黑无 ✕ 字形，换 Symbol */
        x.setMargin(new Insets(0, 6, 0, 6));
        x.setForeground(new Color(0x8A93A6));
        x.setFocusPainted(false);
        x.setBorderPainted(false);
        x.addActionListener(e -> { if (perfTimer != null) perfTimer.stop(); perfDlg.dispose(); });
        head.add(x, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        /* 指标区：四行（处理器 / 内存 / 引擎 / 音频设备）——白底黑字高亮 */
        JPanel body = new JPanel(new java.awt.GridLayout(4, 2, 12, 10));
        body.setOpaque(false);
        perfCpu = new JLabel("--"); perfMem = new JLabel("--"); perfEng = new JLabel("--"); perfDev = new JLabel("--");
        Font pf = new Font("Microsoft YaHei", Font.BOLD, 13);
        for (JLabel l : new JLabel[]{perfCpu, perfMem, perfEng, perfDev}) { l.setForeground(new Color(0x2A3244)); l.setFont(pf); }
        Font lf = new Font("Microsoft YaHei", Font.PLAIN, 12);
        JLabel t1 = new JLabel("处理器占用"); JLabel t2 = new JLabel("内存占用");
        JLabel t3 = new JLabel("引擎状态"); JLabel t4 = new JLabel("音频设备");
        for (JLabel l : new JLabel[]{t1, t2, t3, t4}) { l.setForeground(new Color(0x8A93A6)); l.setFont(lf); }
        body.add(t1); body.add(perfCpu);
        body.add(t2); body.add(perfMem);
        body.add(t3); body.add(perfEng);
        body.add(t4); body.add(perfDev);
        card.add(body, BorderLayout.CENTER);

        perfDlg.setContentPane(card);
        perfDlg.pack();
        perfDlg.setLocationRelativeTo(frame);
        /* 卡片拖拽（无边框窗口） */
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) {
                    perfDlg.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
                }
            }
        });
        refreshPerf();
        perfTimer = new javax.swing.Timer(1000, e -> refreshPerf());
        perfTimer.start();
        perfDlg.setVisible(true);
    }

    private void refreshPerf() {
        if (perfCpu == null) return;
        try {
            com.sun.management.OperatingSystemMXBean os =
                    (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            double cpu = os.getSystemCpuLoad() * 100.0;
            long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
            perfCpu.setText(String.format("%.1f%%", cpu));
            perfMem.setText(String.format("%.1f MB", used / 1048576.0));
            perfEng.setText(AudioEngine.AVAILABLE ? "音频引擎运行中" : "音频引擎未加载（按需启动）");
            /* 4.0 小5：音频设备变更检测 → 重启引导提示 */
            String dev = "无音频设备";
            try {
                javax.sound.sampled.Mixer.Info[] mixers = javax.sound.sampled.AudioSystem.getMixerInfo();
                if (mixers.length > 0) {
                    String n = mixers[0].getName();
                    dev = n.length() > 26 ? n.substring(0, 26) + "…" : n;
                }
            } catch (Exception ignore) { }
            if (lastDevice == null) {
                lastDevice = dev;
            } else if (!lastDevice.equals(dev)) {
                lastDevice = dev;
                if (perfDlg != null && perfDlg.isVisible()) {
                    JOptionPane.showMessageDialog(perfDlg,
                            "检测到音频设备变更（当前：" + dev + "）。\n建议重启软件以应用新设备设置。",
                            "设备变更提示", JOptionPane.INFORMATION_MESSAGE);
                }
            }
            perfDev.setText(dev);
        } catch (Exception ex) {
            perfCpu.setText("--"); perfMem.setText("--"); perfEng.setText("--");
        }
    }

    /* ==================== 4.0 全局小5：操作与导出日志面板（内存 200 条 + debug.log 文件） ==================== */
    private JDialog logDlg = null;
    private JList<String> logList = null;
    private final DefaultListModel<String> logModel = new DefaultListModel<>();
    private javax.swing.Timer logRefreshTimer = null;   /* 4.0.1：日志窗口打开时定时自动刷新 */

    private void openLogDialog() {
        if (logDlg != null) { refreshLogPanel(); logDlg.setVisible(true); logDlg.toFront(); return; }
        logDlg = new JDialog(frame, "", false);
        logDlg.setUndecorated(true);
        final RoundedCard card = new RoundedCard(new Color(0xF4F6F5));   /* 4.0.1：日志窗口浅色化（浅灰底） */
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));
        JPanel head = new JPanel(new BorderLayout(4, 0));
        head.setOpaque(false);
        JLabel t = new JLabel("操作与导出日志");
        t.setForeground(new Color(0x2A3244));
        t.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.add(t, BorderLayout.WEST);
        JButton x = new RoundedButton("✕", Theme.col(0xE8ECEA, 0x2A3244));   /* 4.0.1：日志窗口按钮圆角化 */
        x.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));   /* 4.0.1：雅黑无 ✕ 字形会画成方块，换 Symbol */
        x.setMargin(new Insets(0, 6, 0, 6));
        x.setForeground(new Color(0x8A93A6));
        x.setFocusPainted(false);
        x.setBorderPainted(false);
        x.addActionListener(e -> logDlg.dispose());
        head.add(x, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        logList = new JList<>(logModel);
        logList.setBackground(Color.WHITE);
        logList.setForeground(new Color(0x2A3244));
        logList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));   /* 4.0.1：Consolas 缺中文字形会把歌名画成 ####，换雅黑 */
        logList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object v, int idx, boolean isSel, boolean hasFocus) {
                super.getListCellRendererComponent(list, v, idx, isSel, hasFocus);
                setBackground(isSel ? new Color(0x31C27C) : Color.WHITE);
                setForeground(isSel ? Color.WHITE : new Color(0x2A3244));
                setBorder(BorderFactory.createEmptyBorder(3, 10, 3, 10));
                return this;
            }
        });
        JScrollPane sp = new JScrollPane(logList);
        sp.setPreferredSize(new java.awt.Dimension(420, 240));
        sp.setBorder(BorderFactory.createLineBorder(new Color(0xDCE1E6)));
        sp.getViewport().setBackground(Color.WHITE);
        attachFastWheel(sp);
        card.add(sp, BorderLayout.CENTER);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        JButton refresh = new RoundedButton("刷新", Theme.col(0xE8ECEA, 0x2A3244));   /* 4.0.1：圆角浅灰 */
        refresh.setFocusPainted(false);
        refresh.addActionListener(e -> refreshLogPanel());
        JButton clear = new RoundedButton("清空显示", Theme.col(0xE8ECEA, 0x2A3244));
        clear.setFocusPainted(false);
        clear.addActionListener(e -> logModel.clear());
        JButton openFile = new RoundedButton("打开日志文件", Theme.col(0xE8ECEA, 0x2A3244));
        openFile.setFocusPainted(false);
        openFile.addActionListener(e -> {
            try { java.awt.Desktop.getDesktop().open(new java.io.File(USER_DIR, "debug.log")); }
            catch (Exception ex) { setStatus("日志文件打开失败：" + ex.getMessage(), 2); }
        });
        JButton close = new RoundedButton("关闭", C_ACCENT);   /* 4.0.1：关闭=聆境绿主键 */
        close.setFocusPainted(false);
        close.addActionListener(e -> logDlg.dispose());
        JButton cacheBtn = new RoundedButton("缓存管理", Theme.col(0xE8ECEA, 0x2A3244));
        cacheBtn.setFocusPainted(false);
        cacheBtn.setToolTipText("资源缓存管理器：各缓存目录占用 + 一键清理过期缓存（全局大5）");
        cacheBtn.addActionListener(e -> openCacheDialog());
        btns.add(refresh); btns.add(clear); btns.add(openFile); btns.add(cacheBtn); btns.add(close);
        card.add(btns, BorderLayout.SOUTH);

        logDlg.setContentPane(card);
        logDlg.pack();
        logDlg.setLocationRelativeTo(frame);
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) logDlg.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
            }
        });
        /* 4.0.1：打开时启动 2s 定时刷新，窗口关闭时自动停（日志实时滚动，不用手动点刷新） */
        if (logRefreshTimer != null) logRefreshTimer.stop();
        logRefreshTimer = new javax.swing.Timer(2000, e -> { if (logDlg != null && logDlg.isVisible()) refreshLogPanel(); });
        logRefreshTimer.start();
        logDlg.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent e) { if (logRefreshTimer != null) logRefreshTimer.stop(); }
        });
        refreshLogPanel();
        logDlg.setVisible(true);
    }

    private void refreshLogPanel() {
        logModel.clear();
        synchronized (opLogBuffer) {
            for (int i = opLogBuffer.size() - 1; i >= 0; i--) logModel.addElement(opLogBuffer.get(i));   /* 新→旧 */
        }
    }

    /* ==================== 4.0 全局大5：资源缓存管理器（各缓存目录占用 + 立即清理） ==================== */
    private JDialog cacheDlg = null;
    private JLabel cacheInfoLab = null;

    private void openCacheDialog() {
        if (cacheDlg != null) { refreshCachePanel(); cacheDlg.setVisible(true); cacheDlg.toFront(); return; }
        cacheDlg = new JDialog(frame, "", false);
        cacheDlg.setUndecorated(true);
        final RoundedCard card = new RoundedCard(new Color(0xF4F6F5));   /* 4.0.1：缓存管理器浅色化 */
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));
        JPanel head = new JPanel(new BorderLayout(4, 0));
        head.setOpaque(false);
        JLabel t = new JLabel("资源缓存管理器");
        t.setForeground(new Color(0x2A3244));
        t.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.add(t, BorderLayout.WEST);
        JButton x = new RoundedButton("✕", Theme.col(0xE8ECEA, 0x2A3244));   /* 4.0.1：圆角 */
        x.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));   /* 4.0.1：雅黑无 ✕ 字形会画成方块，换 Symbol */
        x.setMargin(new Insets(0, 6, 0, 6));
        x.setForeground(new Color(0x8A93A6));
        x.setFocusPainted(false);
        x.setBorderPainted(false);
        x.addActionListener(e -> cacheDlg.dispose());
        head.add(x, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        cacheInfoLab = new JLabel(" ");
        cacheInfoLab.setForeground(new Color(0x2A3244));
        cacheInfoLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        card.add(cacheInfoLab, BorderLayout.CENTER);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        JButton clean = new RoundedButton("立即清理过期缓存", C_ACCENT);   /* 4.0.1：主操作聆境绿圆角 */
        clean.setFocusPainted(false);
        clean.addActionListener(e -> {
            cleanCacheNow();
            refreshCachePanel();
            setStatus("缓存已清理（30 天以上旧文件 + 超 3GB 限额回收）", 0);
            opLog("手动清理资源缓存完成");
        });
        JButton refresh = new RoundedButton("刷新", Theme.col(0xE8ECEA, 0x2A3244));
        refresh.setFocusPainted(false);
        refresh.addActionListener(e -> refreshCachePanel());
        JButton close = new RoundedButton("关闭", Theme.col(0xE8ECEA, 0x2A3244));   /* 4.0.1：浅灰圆角 */
        close.setFocusPainted(false);
        close.addActionListener(e -> cacheDlg.dispose());
        btns.add(clean); btns.add(refresh); btns.add(close);
        card.add(btns, BorderLayout.SOUTH);

        cacheDlg.setContentPane(card);
        cacheDlg.pack();
        cacheDlg.setLocationRelativeTo(frame);
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) cacheDlg.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
            }
        });
        refreshCachePanel();
        cacheDlg.setVisible(true);
    }

    private void refreshCachePanel() {
        if (cacheInfoLab == null) return;
        StringBuilder sb = new StringBuilder("<html>");
        long totalAll = 0;
        String[][] dirs = {
                {"转码缓存（音频素材预加载）", CACHE_DIR},
                {"封面缓存", USER_DIR + "\\covers"},
                {"AI 人声分离缓存", VOCAL_DIR},
                {"AI 旋律提取缓存", MELODY_DIR},
                {"AI 和弦识别缓存", CHORD_DIR},
                {"编曲工程目录", USER_DIR + "\\composer_projects"},
        };
        for (String[] d : dirs) {
            long sz = dirSize(new File(d[1]));
            totalAll += sz;
            sb.append(d[0]).append("：").append(fmtSize(sz)).append("<br>");
        }
        sb.append("<br><b>缓存总量：" + fmtSize(totalAll) + "</b>（转码缓存超 3GB 自动回收至 2.4GB，30 天以上旧文件自动清理）");
        sb.append("</html>");
        cacheInfoLab.setText(sb.toString());
        cacheDlg.pack();
    }

    private static long dirSize(java.io.File d) {
        if (d == null || !d.isDirectory()) return 0;
        long s = 0;
        java.io.File[] fs = d.listFiles();
        if (fs == null) return 0;
        for (java.io.File f : fs) { if (f.isFile()) s += f.length(); else s += dirSize(f); }
        return s;
    }

    private static String fmtSize(long bytes) {
        if (bytes >= 1073741824L) return String.format("%.2f GB", bytes / 1073741824.0);
        if (bytes >= 1048576L) return String.format("%.1f MB", bytes / 1048576.0);
        if (bytes >= 1024L) return String.format("%.1f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private void cleanCacheNow() {
        try {
            long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
            for (String dir : new String[]{CACHE_DIR, USER_DIR + "\\covers", VOCAL_DIR}) {
                File d = new File(dir);
                if (!d.isDirectory()) continue;
                File[] fs = d.listFiles();
                if (fs == null) continue;
                for (File f : fs) if (f.isFile() && f.lastModified() < cutoff) f.delete();
            }
            final long MAX_CACHE = 3L * 1024 * 1024 * 1024;
            final long TARGET_CACHE = (long) (MAX_CACHE * 0.8);
            File cd = new File(CACHE_DIR);
            File[] cf = cd.isDirectory() ? cd.listFiles() : null;
            if (cf != null && cf.length > 0) {
                java.util.Arrays.sort(cf, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                long total = 0;
                for (File f : cf) if (f.isFile()) total += f.length();
                if (total > MAX_CACHE) {
                    for (File f : cf) {
                        if (total <= TARGET_CACHE) break;
                        if (f.isFile() && f.delete()) total -= f.length();
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /* ==================== 4.0 AI 小1/小2：AI 任务中心（进度面板：排队/运行/结果 + 取消/清空） ==================== */
    private void openAiTaskDialog() {
        if (aiTaskDlg != null) { refreshAiTaskPanel(); aiTaskDlg.setVisible(true); aiTaskDlg.toFront(); return; }
        aiTaskDlg = new JDialog(frame, "", false);
        aiTaskDlg.setUndecorated(true);
        final RoundedCard card = new RoundedCard(Color.WHITE);   /* 白底深字（保证可读） */
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));

        /* 标题行：AI 任务中心 + 关闭 */
        JPanel head = new JPanel(new BorderLayout(4, 0));
        head.setOpaque(false);
        JLabel t = new JLabel("AI 任务中心");
        t.setForeground(new Color(0x1F2328));
        t.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.add(t, BorderLayout.WEST);
        JButton x = new JButton("✕");
        x.setMargin(new Insets(0, 5, 0, 5));
        x.setForeground(new Color(0x6B7280));
        x.setBackground(new Color(0xF1F2F4));
        x.setFocusPainted(false);
        x.setBorderPainted(false);
        x.addActionListener(e -> { if (aiTaskTimer != null) aiTaskTimer.stop(); aiTaskDlg.dispose(); });
        head.add(x, BorderLayout.EAST);
        card.add(head, BorderLayout.NORTH);

        /* 主体：运行中行 + 排队列表 + 统计 + 操作按钮 */
        JPanel body = new JPanel(new BorderLayout(0, 10));
        body.setOpaque(false);
        aiRunLab = new JLabel("当前任务：无");
        aiRunLab.setForeground(new Color(0x1F2328));
        aiRunLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        body.add(aiRunLab, BorderLayout.NORTH);

        JPanel mid = new JPanel(new BorderLayout(0, 6));
        mid.setOpaque(false);
        aiRunBar = new JProgressBar(0, 100);
        aiRunBar.setValue(0);
        aiRunBar.setStringPainted(true);
        aiRunBar.setPreferredSize(new java.awt.Dimension(320, 16));
        mid.add(aiRunBar, BorderLayout.NORTH);
        JLabel qLab = new JLabel("排队队列（" + batchSplitQueue.size() + " 首）：");
        qLab.setForeground(new Color(0x6B7280));
        qLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        mid.add(qLab, BorderLayout.CENTER);
        final DefaultListModel<String> model = new DefaultListModel<>();
        aiQueueList = new JList<>(model);
        aiQueueList.setBackground(Color.WHITE);
        aiQueueList.setForeground(new Color(0x1F2328));
        aiQueueList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        aiQueueList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        aiQueueList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object v, int idx, boolean isSel, boolean hasFocus) {
                super.getListCellRendererComponent(list, v, idx, isSel, hasFocus);
                setBackground(isSel ? new Color(0xE6F7EF) : Color.WHITE);
                setForeground(isSel ? new Color(0x1FA66B) : new Color(0x1F2328));
                setBorder(BorderFactory.createEmptyBorder(3, 8, 3, 8));
                return this;
            }
        });
        JScrollPane sp = new JScrollPane(aiQueueList);
        sp.setPreferredSize(new java.awt.Dimension(330, 150));
        sp.setBorder(BorderFactory.createLineBorder(new Color(0xD8D8DE)));
        sp.getViewport().setBackground(Color.WHITE);
        attachFastWheel(sp);
        mid.add(sp, BorderLayout.SOUTH);
        body.add(mid, BorderLayout.CENTER);

        aiStatLab = new JLabel("已完成：成功 0 首 / 失败 0 首（共 0 首）");
        aiStatLab.setForeground(new Color(0x6B7280));
        aiStatLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        body.add(aiStatLab, BorderLayout.SOUTH);

        /* 按钮行：取消当前任务 / 清空队列 / 关闭（4.1.4：RoundedButton 圆润化） */
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        JButton cancelBtn = new RoundedButton("取消当前任务", new Color(0xFDE2E2));
        cancelBtn.setForeground(new Color(0xC0392B));
        cancelBtn.addActionListener(e -> {
            if (!batchSplitting || batchCancelFlag) return;
            batchCancelFlag = true;
            if (batchProc != null) { try { batchProc.destroy(); } catch (Exception ignore) {} }
            statusLabel.setText("正在取消当前 AI 任务…");
        });
        JButton clearBtn = new RoundedButton("清空队列", new Color(0xF1F2F4));
        clearBtn.addActionListener(e -> {
            batchSplitQueue.clear();
            refreshAiTaskPanel();
            statusLabel.setText("已清空 AI 任务队列");
        });
        JButton closeBtn = new RoundedButton("关闭", C_ACCENT);
        closeBtn.addActionListener(e -> { if (aiTaskTimer != null) aiTaskTimer.stop(); aiTaskDlg.dispose(); });
        btns.add(cancelBtn); btns.add(clearBtn); btns.add(closeBtn);
        body.add(btns, BorderLayout.SOUTH);

        card.add(body, BorderLayout.CENTER);
        aiTaskDlg.setContentPane(card);
        aiTaskDlg.pack();
        aiTaskDlg.setLocationRelativeTo(frame);
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) aiTaskDlg.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
            }
        });

        aiTaskTimer = new javax.swing.Timer(800, e -> refreshAiTaskPanel());
        aiTaskTimer.start();
        refreshAiTaskPanel();
        aiTaskDlg.setVisible(true);
    }

    /** 刷新 AI 任务面板内容（运行任务 / 排队列表 / 统计） */
    private void refreshAiTaskPanel() {
        if (aiTaskDlg == null) return;
        final java.util.List<String> queueNames = new java.util.ArrayList<>();
        for (Song s : batchSplitQueue) queueNames.add(s.displayShort());
        if (aiRunLab != null) {
            if (batchSplitting && batchCurrentDisp != null) {
                aiRunLab.setText("当前任务：AI 分离（" + batchCurrentDisp + "）…");
            } else {
                aiRunLab.setText("当前任务：无（" + queueNames.size() + " 首排队）");
            }
        }
        if (aiRunBar != null) {
            /* 4.1.4：真实百分比进度条——已完成首数/总数，当前正在处理的那首按一半算 */
            int done = batchSplitOk + batchSplitFail;
            int prog = 0;
            if (batchSplitTotal > 0) {
                prog = (int) (done * 100.0 / batchSplitTotal);
                if (batchSplitting) prog = Math.min(95, prog + (100 / batchSplitTotal) / 2);
            } else if (!batchSplitting) {
                prog = 0;
            }
            if (!batchSplitting && batchSplitTotal > 0) prog = 100;
            aiRunBar.setValue(prog);
            aiRunBar.setString(prog + "%");
        }
        if (aiQueueList != null) {
            DefaultListModel<String> m = (DefaultListModel<String>) aiQueueList.getModel();
            m.clear();
            for (String n : queueNames) m.addElement(n);
        }
        if (aiStatLab != null) {
            aiStatLab.setText("已完成：成功 " + batchSplitOk + " 首 / 失败 " + batchSplitFail + " 首（本批共 " + batchSplitTotal + " 首）");
        }
    }

    /** 4.0 AI 小5：AI 总开关联动（歌库 4 个分离按钮 + 2 个批量按钮统一置灰/恢复） */
    private void applyAiEnabled() {
        boolean on = AI_ENABLED;
        for (JButton b : new JButton[]{vocalBtn, instBtn, karaBtn, mixBtn, batchSplitBtn, batchInstBtn}) {
            if (b != null) b.setEnabled(on);
        }
        if (aiToggleBtn != null) {
            aiToggleBtn.setSelected(on);
            aiToggleBtn.setText(on ? "AI 开" : "AI 关");
            aiToggleBtn.setToolTipText(on ? "AI 功能已开启（点击关闭全部 AI 入口）" : "AI 功能已关闭（点击开启）");
        }
    }

    /* ==================== 4.0 全局小1：全新启动页（最近工程 / 新建工程 / 导入工程 / 进入主界面） ==================== */
    private javax.swing.JWindow splashWin = null;

    private void showStartPage() {
        if (splashWin != null && splashWin.isVisible()) return;
        splashWin = new javax.swing.JWindow(frame);
        final RoundedCard card = new RoundedCard(new Color(0xF7F8FA));   /* 启动页固定浅色，不跟随主题 */
        card.setLayout(new BorderLayout(0, 14));
        card.setBorder(BorderFactory.createEmptyBorder(26, 30, 22, 30));

        /* 标题区 */
        JPanel head = new JPanel(new BorderLayout(0, 4));
        head.setOpaque(false);
        JLabel logo = new JLabel("聆境  EchoRealm");
        logo.setForeground(C_ACCENT);
        logo.setFont(new Font("Microsoft YaHei", Font.BOLD, 22));
        head.add(logo, BorderLayout.NORTH);
        JLabel sub = new JLabel("音频工作站 · V4.2（AI 任务中心已就绪）");
        sub.setForeground(new Color(0x6B7280));
        sub.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        head.add(sub, BorderLayout.SOUTH);
        card.add(head, BorderLayout.NORTH);

        /* 最近工程 */
        JPanel body = new JPanel(new BorderLayout(0, 8));
        body.setOpaque(false);
        JLabel recLab = new JLabel("最近工程（双击打开）");
        recLab.setForeground(new Color(0x6B7280));
        recLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        body.add(recLab, BorderLayout.NORTH);
        java.io.File projDir = new java.io.File(System.getProperty("user.dir") + "\\composer_projects");
        final DefaultListModel<String> pm = new DefaultListModel<>();
        JList<String> projList = new JList<>(pm);
        projList.setBackground(Color.WHITE);
        projList.setForeground(new Color(0x3A4048));
        projList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        projList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object v, int idx, boolean isSel, boolean hasFocus) {
                super.getListCellRendererComponent(list, v, idx, isSel, hasFocus);
                setBackground(isSel ? new Color(0xE6F7EF) : Color.WHITE);
                setForeground(isSel ? C_ACCENT : new Color(0x3A4048));
                setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
                return this;
            }
        });
        java.io.File[] jsons = (projDir.exists()) ? projDir.listFiles((d, n) -> n.toLowerCase().endsWith(".json")) : null;
        final java.util.List<java.io.File> recents = new java.util.ArrayList<>();
        if (jsons != null) {
            java.util.Arrays.sort(jsons, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (int i = 0; i < Math.min(6, jsons.length); i++) { recents.add(jsons[i]); pm.addElement(jsons[i].getName()); }
        }
        if (pm.isEmpty()) pm.addElement("（暂无工程，点下方「新建工程」开始创作）");
        projList.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2 && projList.getSelectedIndex() >= 0 && projList.getSelectedIndex() < recents.size()) {
                    openComposer();
                    composerPanel.openProjectFile(recents.get(projList.getSelectedIndex()));
                    splashWin.dispose();
                }
            }
        });
        JScrollPane sp = new JScrollPane(projList);
        sp.setPreferredSize(new java.awt.Dimension(360, 170));
        sp.setBorder(BorderFactory.createLineBorder(new Color(0xD8DEE4)));
        sp.getViewport().setBackground(Color.WHITE);
        attachFastWheel(sp);
        body.add(sp, BorderLayout.CENTER);
        card.add(body, BorderLayout.CENTER);

        /* 按钮行：新建工程 / 导入工程 / 进入主界面（自绘圆角按钮，固定浅色，文字不被边框盖住） */
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        JButton newBtn = roundedSplashButton("新建工程", new Color(0xF0F2F5), new Color(0x3A4048));
        newBtn.addActionListener(e -> { openComposer(); splashWin.dispose(); });
        JButton impBtn = roundedSplashButton("导入工程", new Color(0xF0F2F5), new Color(0x3A4048));
        impBtn.addActionListener(e -> { openComposer(); composerPanel.openProject(); splashWin.dispose(); });
        JButton enterBtn = roundedSplashButton("进入主界面", C_ACCENT, Color.WHITE);
        enterBtn.addActionListener(e -> splashWin.dispose());
        btns.add(newBtn); btns.add(impBtn); btns.add(enterBtn);
        card.add(btns, BorderLayout.SOUTH);

        splashWin.setContentPane(card);
        splashWin.pack();
        splashWin.setLocationRelativeTo(frame);
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mousePressed(java.awt.event.MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseDragged(java.awt.event.MouseEvent e) {
                if (drag[0] != null) splashWin.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
            }
        });
        splashWin.setVisible(true);
    }

    /* 启动页圆角按钮：自绘圆角底 + 文字最后画（避免边框填充盖住文字），固定前景色不随主题 */
    private JButton roundedSplashButton(String text, Color bg, Color fg) {
        JButton b = new JButton(text) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(getBackground());
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 10, 10);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        b.setBackground(bg);
        b.setForeground(fg);
        b.setBorder(BorderFactory.createEmptyBorder(3, 14, 3, 14));
        b.setContentAreaFilled(false);
        b.setOpaque(false);
        b.setFocusPainted(false);
        b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    /* ==================== 4.0 引擎大2：DSP 管线框架（可视化效果器链） ==================== */
    private JDialog dspDlg = null;    private javax.swing.Timer dspTimer = null;
    private JLabel[] dspNodeLabels = null;

    private void openDspPipelineDialog() {
        if (dspDlg != null) { refreshDspNodes(); dspDlg.setVisible(true); dspDlg.toFront(); return; }
        dspDlg = new JDialog(frame, "", false);
        dspDlg.setUndecorated(true);
        RoundedCard card = new RoundedCard(new Color(0x0B0B0D));
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));
        JPanel head = new JPanel(new BorderLayout(4, 0));
        head.setOpaque(false);
        JLabel t = new JLabel("DSP 管线框架");
        t.setForeground(C_TEXT);
        t.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.add(t, BorderLayout.WEST);
        JLabel sub = new JLabel("模块化效果器链 · 串行处理 · 实时状态");
        sub.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        sub.setForeground(C_SUB);
        JPanel headBox = new JPanel(new BorderLayout(4, 2));
        headBox.setOpaque(false);
        headBox.add(head, BorderLayout.NORTH);
        headBox.add(sub, BorderLayout.SOUTH);
        JButton x = new JButton("✕");
        x.setMargin(new Insets(0, 5, 0, 5));
        x.setForeground(C_SUB);
        x.setBackground(new Color(0x1C1C20));
        x.setFocusPainted(false);
        x.setBorderPainted(false);
        x.addActionListener(e -> { if (dspTimer != null) dspTimer.stop(); dspDlg.dispose(); });
        headBox.add(x, BorderLayout.EAST);
        card.add(headBox, BorderLayout.NORTH);

        String[][] nodes = {
            {"1", "智能降噪", "底噪抑制"},
            {"2", "压缩器", "动态控制"},
            {"3", "节奏延迟", "回声反馈"},
            {"4", "立体声增强", "宽度/声像"},
            {"5", "侧链压缩", "ducking"},
            {"6", "母带处理", "LUFS 响度链"},
            {"7", "效果器链 2.0", "失真/滤波/相位"}
        };
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);
        dspNodeLabels = new JLabel[nodes.length];
        for (int i = 0; i < nodes.length; i++) {
            JPanel row = new JPanel(new BorderLayout(10, 0));
            row.setOpaque(false);
            row.setMaximumSize(new Dimension(360, 30));
            JLabel nm = new JLabel(nodes[i][0] + "  " + nodes[i][1] + "　" + nodes[i][2]);
            nm.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            nm.setForeground(C_TEXT);
            row.add(nm, BorderLayout.CENTER);
            JLabel st = new JLabel("○ 关闭");
            st.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
            st.setForeground(C_SUB);
            dspNodeLabels[i] = st;
            row.add(st, BorderLayout.EAST);
            body.add(row);
            if (i < nodes.length - 1) {
                JLabel arrow = new JLabel("        ↓");
                arrow.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                arrow.setForeground(C_ACCENT);
                arrow.setMaximumSize(new Dimension(360, 16));
                body.add(arrow);
            }
        }
        card.add(body, BorderLayout.CENTER);

        JLabel note = new JLabel("状态随混音台各行开关实时变化");
        note.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        note.setForeground(C_SUB);
        JPanel noteBox = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 0));
        noteBox.setOpaque(false);
        noteBox.add(note);
        card.add(noteBox, BorderLayout.SOUTH);

        dspDlg.setContentPane(card);
        dspDlg.pack();
        dspDlg.setLocationRelativeTo(frame);
        final java.awt.Point[] drag = new java.awt.Point[1];
        card.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
        });
        card.addMouseMotionListener(new MouseAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) dspDlg.setLocation(e.getXOnScreen() - drag[0].x, e.getYOnScreen() - drag[0].y);
            }
        });
        refreshDspNodes();
        dspTimer = new javax.swing.Timer(1000, e -> refreshDspNodes());
        dspTimer.start();
        dspDlg.setVisible(true);
    }

    private void refreshDspNodes() {
        if (dspNodeLabels == null) return;
        int width = (mixWidthSlider == null) ? 100 : mixWidthSlider.getValue();
        int pan = (mixPanSlider == null) ? 0 : mixPanSlider.getValue();
        boolean[] st = new boolean[]{
                (mixNoiseToggle != null && mixNoiseToggle.isSelected()),
                (mixCompToggle != null && mixCompToggle.isSelected()),
                (mixDelayMixSlider != null && mixDelayMixSlider.getValue() > 0),
                (width != 100 || pan != 0),
                (mixScOn && mixScTrigger != null && mixScTrigger.getSelectedIndex() > 0),
                (mixMasterToggle != null && mixMasterToggle.isSelected()),
                (mixFxOn && fxChainEnabled())
        };
        for (int i = 0; i < dspNodeLabels.length && i < st.length; i++) {
            dspNodeLabels[i].setText(st[i] ? "● 启用" : "○ 关闭");
            dspNodeLabels[i].setForeground(st[i] ? C_ACCENT : C_SUB);
        }
    }

    /* V4.0 M3：圆角导航项（自绘圆角底，选中=浅主色底+主色字，悬停=浅灰） */
    private class RoundedNav extends JPanel {
        private final JLabel iconLb, textLb;
        private boolean active = false, hover = false;
        RoundedNav(javax.swing.Icon ic, String txt, Runnable onClick) {
            super(new BorderLayout(8, 0));
            setOpaque(false);
            setMaximumSize(new Dimension(150, 38));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            iconLb = new JLabel(ic);
            iconLb.setPreferredSize(new Dimension(20, 16));
            textLb = new JLabel(txt);
            textLb.setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
            add(iconLb, BorderLayout.WEST);
            add(textLb, BorderLayout.CENTER);
            addMouseListener(new MouseAdapter() {
                public void mousePressed(MouseEvent e) { if (onClick != null) onClick.run(); }
                public void mouseEntered(MouseEvent e) { hover = true; refreshColors(); }
                public void mouseExited(MouseEvent e) { hover = false; refreshColors(); }
            });
        }
        void setActive(boolean a) { active = a; refreshColors(); }
        private void refreshColors() {
            iconLb.setForeground(active ? C_ACCENT : C_SUB);
            textLb.setForeground(active ? C_ACCENT : (hover ? C_TEXT : C_TEXT));
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (active) g2.setColor(C_NAV_ACTIVE_BG);
            else if (hover) g2.setColor(C_HOVER);
            else g2.setColor(new Color(0, 0, 0, 0));
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, Theme.RADIUS_SM, Theme.RADIUS_SM);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /* --- 中部：左导航 + 中间歌曲表格 + 右（封面+频谱+均衡器） --- */
    private JComponent buildCenter() {
        /* 左：窄导航栏（对齐 MORIN：只保留「本地音乐」一个栏目） */
        JPanel nav = new JPanel(new BorderLayout());
        nav.setBackground(C_NAV_BG);
        nav.setBorder(new EmptyBorder(14, 12, 14, 12));
        nav.setPreferredSize(new Dimension(128, 0));   /* 左导航收窄，把空间让给表格 */

        /* 导航头部：小标签（顶部栏已有品牌 Logo，这里不重复） */
        JPanel navHead = new JPanel(new BorderLayout(8, 0));
        navHead.setBackground(C_NAV_BG);
        navHead.setBorder(new EmptyBorder(0, 2, 10, 2));
        JLabel navName = new JLabel("音乐库");
        navName.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        navName.setForeground(C_SUB);
        navHead.add(navName, BorderLayout.CENTER);
        nav.add(navHead, BorderLayout.NORTH);

        /* 导航项列表：只保留「本地音乐」（选中态，主蓝） */
        JPanel navItems = new JPanel();
        navItems.setLayout(new BoxLayout(navItems, BoxLayout.Y_AXIS));
        navItems.setBackground(C_NAV_BG);
        navItems.setBorder(new EmptyBorder(18, 0, 0, 0));

        navLocalItem = new RoundedNav(new NavIcon(NavIcon.MUSIC, 16, C_ACCENT), "本地音乐", this::showLocalView);
        navLocalItem.setBackground(C_NAV_ACTIVE_BG);
        navItems.add(navLocalItem);

        /* 「最近播放」：从 MySQL 读取最近播放记录（在本地音乐下方，不动整体布局） */
        navRecentItem = new RoundedNav(new NavIcon(NavIcon.CLOCK, 16, C_SUB), "最近播放", this::showRecentView);
        navItems.add(navRecentItem);

        /* 「已分离」：列出已有人声/乐器缓存的歌，方便直接挑已分离的播放 */
        navSplitItem = new RoundedNav(new NavIcon(NavIcon.SPLIT, 16, C_SUB), "已分离", this::showSplitView);
        navItems.add(navSplitItem);

        /* 「AI换声」：列出 AI 换声完成的歌（周杰伦 2004 音色） */
        navAiItem = new RoundedNav(new NavIcon(NavIcon.AI, 16, C_SUB), "AI 换声", this::showAiView);
        navItems.add(navAiItem);

        /* 2.1 功能④「我的收藏」：右键歌曲收藏，这里一键只看收藏 */
        navFavItem = new RoundedNav(new NavIcon(NavIcon.FAV, 16, C_SUB), "我的收藏", this::showFavView);
        navItems.add(navFavItem);

        /* 4.3 智能歌单：按 BPM / 响度自动分类 */
        navSmartItem = new RoundedNav(new NavIcon(NavIcon.AI, 16, C_SUB), "智能歌单", this::showSmartView);
        navItems.add(navSmartItem);

        /* X3 听歌报告（v3.6）：独立报告窗口入口 */
        navReportItem = new RoundedNav(new NavIcon(NavIcon.REPORT, 16, C_SUB), "听歌报告", this::showReportView);
        navItems.add(navReportItem);

        navItems.add(Box.createVerticalStrut(8));
        JLabel navHint = new JLabel("本地播放 · 7 种格式");
        navHint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        navHint.setForeground(C_SUB);
        navHint.setToolTipText("仅本地播放，支持 FLAC / MP3 / WAV / OGG / M4A / AAC / APE");
        navItems.add(navHint);
        nav.add(navItems, BorderLayout.CENTER);

        /* 导航底部：选文件夹入口 */
        JButton navPick = new FlatTextButton("选择音乐文件夹", C_ACCENT);
        navPick.addActionListener(e -> chooseFolder());
        JPanel navFoot = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        navFoot.setBackground(C_NAV_BG);
        navFoot.add(navPick);
        nav.add(navFoot, BorderLayout.SOUTH);

        /* 中：歌曲表格（对齐 MORIN：勾选 / 歌曲 / 歌手 / 专辑 / 时长 / BPM / 调性 / 标签） */
        songTableModel = new SongTableModel(listModel, bpmCache, keyCache, checkedPaths);
        songTable = new JTable(songTableModel);
        songTable.setRowHeight(36);
        songTable.setShowVerticalLines(false);
        songTable.setShowHorizontalLines(true);
        songTable.setGridColor(C_PANEL2);
        songTable.setBackground(C_PANEL);
        songTable.setForeground(C_TEXT);
        songTable.setSelectionBackground(C_SELECT);   /* V4.0：选中行=浅主色 */
        songTable.setSelectionForeground(C_ACCENT);
        songTable.setFont(new Font("Microsoft YaHei", Font.PLAIN, 14));
        songTable.setBorder(new EmptyBorder(4, 6, 4, 6));
        songTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);   /* X4：支持多选 */
        songTable.getTableHeader().setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        songTable.getTableHeader().setForeground(C_SUB);
        songTable.getTableHeader().setBackground(C_HEADER_BG);   /* V4.0：表头专用底色 */
        songTable.getTableHeader().setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER));
        songTable.getTableHeader().setReorderingAllowed(false);
        songTable.setDefaultRenderer(Object.class, new SongTableRenderer());
        songTable.setDefaultRenderer(String.class, new SongTableRenderer());
        /* 4.1.4：列头排序——点列头切换升/降，中文按拼音排，数值列按数值排 */
        {
            javax.swing.table.TableRowSorter<SongTableModel> sorter = new javax.swing.table.TableRowSorter<>(songTableModel);
            songSorter = sorter;
            java.text.Collator zhCollator = java.text.Collator.getInstance(java.util.Locale.CHINA);
            sorter.setComparator(1, zhCollator);   /* 歌名：拼音 */
            sorter.setComparator(2, zhCollator);   /* 歌手：拼音 */
            sorter.setComparator(5, new java.util.Comparator<String>() {  /* 时长：数值 */
                public int compare(String a, String b) { return fmtDur(a) - fmtDur(b); }
                private int fmtDur(String s) {
                    try { String[] p = s.split(":"); return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]); }
                    catch (Exception e) { return 0; }
                }
            });
            sorter.setComparator(6, new java.util.Comparator<String>() {  /* BPM：数值 */
                public int compare(String a, String b) {
                    try { return (int)(Double.parseDouble(a) - Double.parseDouble(b)); } catch (Exception e) { return 0; }
                }
            });
            songTable.setRowSorter(sorter);
        }
        /* 列宽：初始合理分配，min/max 尽量放宽，用户可以在表头拖动分隔线自由调（所有页面共用这张表）；
         * 调性列保持足够的初始宽度，AUTO_RESIZE_SUBSEQUENT_COLUMNS 让拖某一列时它右侧的列吸收变化。 */
        songTable.getColumnModel().getColumn(0).setPreferredWidth(44);
        songTable.getColumnModel().getColumn(0).setMaxWidth(90);
        songTable.getColumnModel().getColumn(1).setPreferredWidth(270);
        songTable.getColumnModel().getColumn(1).setMinWidth(100);
        songTable.getColumnModel().getColumn(2).setPreferredWidth(125);
        songTable.getColumnModel().getColumn(2).setMinWidth(60);
        songTable.getColumnModel().getColumn(3).setPreferredWidth(70);
        songTable.getColumnModel().getColumn(3).setMinWidth(50);
        songTable.getColumnModel().getColumn(4).setPreferredWidth(70);
        songTable.getColumnModel().getColumn(4).setMinWidth(50);
        songTable.getColumnModel().getColumn(5).setPreferredWidth(80);
        songTable.getColumnModel().getColumn(5).setMinWidth(60);
        songTable.getColumnModel().getColumn(6).setPreferredWidth(52);
        songTable.getColumnModel().getColumn(6).setMinWidth(40);
        /* 调性：初始给足宽度显示 "G major"，不封顶，用户可拖分隔线继续调 */
        songTable.getColumnModel().getColumn(7).setPreferredWidth(90);
        songTable.getColumnModel().getColumn(7).setMinWidth(60);
        /* 4.2：码率列（自动爬取） */
        songTable.getColumnModel().getColumn(8).setPreferredWidth(82);
        songTable.getColumnModel().getColumn(8).setMinWidth(60);
        songTable.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        /* X4：表头点击 ✓ 列 → 全选 / 全不选 */
        songTable.getTableHeader().addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 1) return;
                int c = songTable.getColumnModel().getColumnIndexAtX(e.getX());
                if (c == 0) {
                    boolean all = true;
                    for (int r = 0; r < songTableModel.getRowCount(); r++) {
                        Song ss = songTableModel.songAt(r);
                        if (ss != null && !checkedPaths.contains(ss.path)) { all = false; break; }
                    }
                    checkedPaths.clear();
                    if (!all) for (int r = 0; r < songTableModel.getRowCount(); r++) {
                        Song ss = songTableModel.songAt(r);
                        if (ss != null) checkedPaths.add(ss.path);
                    }
                    songTableModel.fireTableDataChanged();
                    updateBatchButtons();
                }
            }
        });
        /* 列宽用户可拖 + 持久化：拖动分隔线即存 config.properties（song_cols），重启自动恢复布局 */
        songTable.getColumnModel().addColumnModelListener(new javax.swing.event.TableColumnModelListener() {
            public void columnMarginChanged(javax.swing.event.ChangeEvent e) { saveState(); }
            public void columnAdded(javax.swing.event.TableColumnModelEvent e) {}
            public void columnRemoved(javax.swing.event.TableColumnModelEvent e) {}
            public void columnMoved(javax.swing.event.TableColumnModelEvent e) {}
            public void columnSelectionChanged(javax.swing.event.ListSelectionEvent e) {}
        });
        applySavedColumnWidths();
        /* X4 批量操作：表格上方批量工具栏（勾选 ≥1 首时可用） */
        buildBatchToolbar();        /* 表头：加粗小字 + 深色/浅色跟随主题（动态 renderer，避免构建时固化导致深色模式白底） */
        songTable.getTableHeader().setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        songTable.getTableHeader().setForeground(Theme.isDark() ? new Color(0xF0F3F8) : C_SUB);
        songTable.getTableHeader().setBackground(Theme.isDark() ? new Color(0x222932) : new Color(0xF2F5F4));
        songTable.getTableHeader().setReorderingAllowed(false);
        /* V4.0：强制 BasicTableHeaderUI —— Windows LAF 的 XPStyle 会把表头劫持成系统白底，
         * renderer/背景全部失效（跟弹出菜单被劫持是同一个根源）；Basic 下由 renderer 全权绘制，深色可控。 */
        songTable.getTableHeader().setUI(new javax.swing.plaf.basic.BasicTableHeaderUI());
        songTable.getTableHeader().setDefaultRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean isSel, boolean hasFocus, int row, int col) {
                super.getTableCellRendererComponent(table, value, isSel, hasFocus, row, col);
                setHorizontalAlignment(SwingConstants.LEFT);
                /* 底部横线 + 列间分隔竖线（表头被 XPStyle 劫持修复后需自绘列分隔） */
                setBorder(BorderFactory.createMatteBorder(0, 0, 1, 1, Theme.col(0xE2E6EC, 0x34343A)));
                if (Theme.isDark()) {   /* 深色：深底白色高亮字 */
                    setBackground(new Color(0x222932, true));
                    setOpaque(false);
                    setForeground(new Color(0xF0F3F8));
                } else {                /* 浅色：浅灰底深灰字 */
                    setBackground(new Color(0xF2F5F4, true));
                    setOpaque(false);
                    setForeground(new Color(0x5A6472));
                }
                return this;
            }
        });
        songTable.getTableHeader().setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER));
        /* 悬停行高亮：记录鼠标所在行并重绘，渲染器据此显示浅色背景 */
        songTable.addMouseMotionListener(new MouseAdapter() {
            public void mouseMoved(MouseEvent e) {
                int r = songTable.rowAtPoint(e.getPoint());
                if (r != hoverRow) { hoverRow = r; songTable.repaint(); }
            }
        });
        songTable.addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) { if (e.isPopupTrigger()) showSongMenu(e); }
            public void mouseReleased(MouseEvent e) { if (e.isPopupTrigger()) showSongMenu(e); }
            public void mouseExited(MouseEvent e) { hoverRow = -1; songTable.repaint(); }
            public void mouseClicked(MouseEvent e) {
                /* X4：单击第 0 列（勾选列）切换批量勾选 */
                int cr = songTable.rowAtPoint(e.getPoint());
                int cc = songTable.columnAtPoint(e.getPoint());
                if (cr >= 0 && cc == 0 && e.getClickCount() == 1) {
                    Song cs = songTableModel.songAt(songTable.convertRowIndexToModel(cr));   /* 4.1.4：排序后 view→model */
                    if (cs != null) {
                        if (checkedPaths.contains(cs.path)) checkedPaths.remove(cs.path);
                        else checkedPaths.add(cs.path);
                        songTableModel.fireTableDataChanged();
                        updateBatchButtons();
                    }
                    return;
                }
                if (e.getClickCount() == 2) {
                    int r = songTable.rowAtPoint(e.getPoint());
                    if (r >= 0) {
                        Song s = songTableModel.songAt(songTable.convertRowIndexToModel(r));   /* 4.1.4：排序后 view→model */
                        int i = songs.indexOf(s);
                        if (i >= 0) playAt(i);
                    }
                }
            }
        });

        /* 表格头部：标题 + 搜索框 + 播放全部 */
        JPanel tableHead = new JPanel(new BorderLayout(10, 0));
        tableHead.setBackground(C_PANEL);
        tableHead.setBorder(new EmptyBorder(10, 12, 8, 12));
        JLabel tableTitle = new JLabel("本地音乐 · " + songs.size() + " 首");
        tableTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 14));
        tableTitle.setForeground(C_TEXT);
        JButton playAllBtn = new RoundedButton("播放全部", C_ACCENT);
        playAllBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        playAllBtn.setToolTipText("按当前视图顺序播放全部歌曲");
        playAllBtn.addActionListener(e -> playAllVisible());
        JPanel titleLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        titleLeft.setBackground(C_PANEL);
        titleLeft.add(tableTitle);
        titleLeft.add(playAllBtn);
        tableHead.add(titleLeft, BorderLayout.WEST);
        searchField = new JTextField();
        searchField.setToolTipText("输入歌名或歌手搜索");
        searchField.setPreferredSize(new Dimension(220, 30));
        searchField.setBackground(C_PANEL2);   /* 圆角底（由 searchBox 圆角边框绘制） */
        searchField.setForeground(C_TEXT);
        searchField.setCaretColor(C_ACCENT);
        searchField.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        searchField.setOpaque(false);          /* V4.0：配合 searchBox 圆角背景，输入区不重复画矩形 */
        searchField.setBorder(new EmptyBorder(0, 0, 0, 0));
        /* 搜索框左边加一个放大镜样式的图标提示 */
        JPanel searchBox = new JPanel(new BorderLayout(6, 0));
        searchBox.setBackground(C_PANEL2);
        searchBox.setOpaque(false);
        searchBox.setBorder(new RoundedBgBorder(14, Theme.col(0xDCE1E6, 0x3E4650)));   /* V4.0：圆润搜索框（描边低调） */
        JLabel searchIcon = new JLabel("🔍");
        searchIcon.setFont(new Font("Segoe UI Emoji", Font.PLAIN, 13));
        searchIcon.setForeground(C_ACCENT);
        searchBox.add(searchIcon, BorderLayout.WEST);
        searchBox.add(searchField, BorderLayout.CENTER);
        searchBox.setPreferredSize(new Dimension(232, 30));
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { applyFilter(); }
            public void removeUpdate(DocumentEvent e) { applyFilter(); }
            public void changedUpdate(DocumentEvent e) { applyFilter(); }
        });
        /* D6 智能歌库：BPM 区间分组筛选（全部/慢速/中速/快速） */
        bpmFilterBox = new JComboBox<>(new String[]{"全部", "慢速 <90", "中速 90-120", "快速 >120"});
        bpmFilterBox.setPreferredSize(new Dimension(96, 26));
        bpmFilterBox.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        bpmFilterBox.setToolTipText("智能歌库：按 BPM 区间分组筛选（后台自动分析入库）");
        styleCombo(bpmFilterBox);   /* 深色：强制 Metal 绘制 + 深底白字（Windows LAF 系统白底问题） */
        bpmFilterBox.addActionListener(e -> { bpmFilterMode = bpmFilterBox.getSelectedIndex(); applyFilter(); });
        JPanel headEast = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        headEast.setBackground(C_PANEL);
        headEast.add(bpmFilterBox);
        headEast.add(searchBox);
        /* 在线搜歌入口：搜索框旁的聆境绿按钮，弹在线搜索对话框 */
        JButton onlineBtn = new RoundedButton("在线搜", C_ACCENT);
        onlineBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        onlineBtn.setToolTipText("在线搜歌：接入 iTunes 开放接口搜索曲目/歌手/专辑，可试听 30 秒并下载到本地");
        onlineBtn.addActionListener(e -> openOnlineSearch());
        headEast.add(onlineBtn);
        tableHead.add(headEast, BorderLayout.EAST);
        tableTitleRef = tableTitle;

        /* 「已分离」细分筛选行：全部 / 人声 / 不插电 / 混音台 / 全部分离（仅进入已分离视图时显示） */
        splitFilterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        splitFilterRow.setBackground(C_PANEL);
        for (int i = 0; i < 5; i++) {
            final int f = i;
            RoundedButton b = new RoundedButton(SPLIT_FILTER_NAMES[i], C_PANEL2);
            b.setMargin(new Insets(2, 8, 2, 8));
            b.setPreferredSize(new Dimension(i == 0 ? 56 : 100, 24));
            b.addActionListener(e -> { splitFilter = f; refreshSplitFilterBtns(); showSplitView(); });
            splitFilterBtns[i] = b;
            splitFilterRow.add(b);
        }
        splitFilterRow.setVisible(false);
        /* 4.3 智能歌单规则行：跑步燃曲 / 安静放松 / 高能热歌 / 深夜耳语 */
        smartFilterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        smartFilterRow.setBackground(C_PANEL);
        for (int i = 0; i < 4; i++) {
            final int f = i;
            RoundedButton b = new RoundedButton(SMART_FILTER_NAMES[i], C_PANEL2);
            b.setMargin(new Insets(2, 8, 2, 8));
            b.setPreferredSize(new Dimension(86, 24));
            b.addActionListener(e -> { smartFilter = f; showSmartView(); });
            smartFilterBtns[i] = b;
            smartFilterRow.add(b);
        }
        smartFilterRow.setVisible(false);
        /* X4：批量操作工具栏行 + 分离筛选行 共用 SOUTH（竖排两层） */
        JPanel headSouth = new JPanel(new BorderLayout());
        headSouth.setBackground(C_PANEL);
        headSouth.add(batchToolbarRow, BorderLayout.NORTH);
        JPanel filterStack = new JPanel(new BorderLayout());
        filterStack.setBackground(C_PANEL);
        filterStack.add(splitFilterRow, BorderLayout.NORTH);
        filterStack.add(smartFilterRow, BorderLayout.SOUTH);
        headSouth.add(filterStack, BorderLayout.SOUTH);
        tableHead.add(headSouth, BorderLayout.SOUTH);

        JPanel center = new JPanel(new BorderLayout());
        center.setBackground(C_PANEL);
        /* v3.6 X3：表格区 / 听歌报告区 双卡片（头部 + 主体），内置切换不弹窗 */
        headCards = new JPanel(new CardLayout());
        headCards.setBackground(C_PANEL);
        headCards.add(tableHead, "headTable");
        JScrollPane tableScroll = new JScrollPane(songTable);
        tableScroll.setBorder(new RoundedBgBorder(14, Theme.col(0xC6CBD4, 0x34343A)));   /* V4.0：表格外框圆润 */
        tableScroll.setOpaque(false);
        tableScroll.setBackground(Theme.C_PANEL2);
        tableScroll.getViewport().setOpaque(false);   /* 4.1.4：视口透明，露出圆角背景 */
        songTable.setOpaque(false);
        setScrollBarStyle(tableScroll);
        bodyCards = new JPanel(new CardLayout());
        bodyCards.setBackground(C_PANEL);
        bodyCards.add(tableScroll, "bodyTable");
        center.add(headCards, BorderLayout.NORTH);
        center.add(bodyCards, BorderLayout.CENTER);

        /* 右：封面 + 频谱 + 均衡器 */
        lrcTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        lrcTitle.setForeground(C_SUB);
        lrcTitle.setBorder(new EmptyBorder(10, 12, 8, 12));

        JPanel rightTop = new JPanel(new BorderLayout());
        rightTop.setBackground(C_PANEL);
        rightTop.setBorder(new RoundedLineBorder(Theme.col(0xE3E7EB, 0x2A313B), Theme.col(0xE3E7EB, 0x2A313B), 8));
        rightTop.add(lrcTitle, BorderLayout.NORTH);   /* 3.0：歌词面板标题（此前漏挂，导致大片空白） */

        /* 专辑封面：仅保留对象（切歌时更新封面缓存），不再显示大封面，只留底部播放条小封面 */
        coverPanel = new CoverPanel();
        coverPanel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        coverPanel.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) { toggleImmersive(); }
        });
        JPanel head = new JPanel(new BorderLayout());
        head.setBackground(C_PANEL);
        JButton searchLrcBtn = new FlatTextButton("搜歌词", C_ACCENT);
        searchLrcBtn.setToolTipText("联网搜索歌词（默认按当前歌曲名/歌手，可修改）");
        searchLrcBtn.addActionListener(e -> manualSearchLyric());
        /* 声纹匹配：用音频指纹找库内同一首歌的歌词（翻唱/改名/错配都能认出来） */
        fpMatchBtn = new RoundedButton("声纹", C_PANEL2);
        fpMatchBtn.setMargin(new Insets(2, 8, 2, 8));
        fpMatchBtn.setToolTipText("音频指纹对齐歌词：用声纹匹配库内同一首歌的歌词（翻唱/改名/歌词错配时用）");
        fpMatchBtn.addActionListener(e -> {
            Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
            matchByFingerprint(cs);
        });
        JPanel lrcBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        lrcBtns.setBackground(C_PANEL);
        lrcBtns.setBorder(new EmptyBorder(0, 0, 8, 10));
        lrcBtns.add(fpMatchBtn);
        lrcBtns.add(searchLrcBtn);

        /* 右侧歌词：自绘平滑滚动组件（复用 lrcModel 数据，当前行绿色居中，缓动滚动不闪烁） */
        sideLrcPanel = new SideLrcPanel();
        head.add(sideLrcPanel, BorderLayout.CENTER);
        head.add(lrcBtns, BorderLayout.SOUTH);   /* 声纹/搜歌词按钮固定在歌词面板底部，不再和歌名抢位置 */

        rightTop.add(head, BorderLayout.CENTER);

        /* 均衡器面板 */
        JPanel eqPanel = buildEqPanel();

        JPanel right = new JPanel(new BorderLayout(0, 8));
        right.setOpaque(false);
        right.setPreferredSize(new Dimension(330, 0));   /* 固定右侧宽度，避免挤压中间表格 */
        right.add(rightTop, BorderLayout.CENTER);
        right.add(eqPanel, BorderLayout.SOUTH);

        /* 三区布局：左导航 150px | 中间表格（弹性）| 右侧功能 320px */
        JPanel main = new JPanel(new BorderLayout(10, 0));
        main.setBackground(C_BG);
        main.setBorder(new EmptyBorder(0, 10, 0, 10));
        main.add(nav, BorderLayout.WEST);
        main.add(center, BorderLayout.CENTER);
        main.add(right, BorderLayout.EAST);
        return main;
    }

    private JPanel buildEqPanel() {
        JPanel eqPanel = new JPanel(new BorderLayout(8, 0));
        eqPanel.setBackground(C_PANEL);
        eqPanel.setBorder(BorderFactory.createCompoundBorder(
                new EmptyBorder(8, 10, 10, 10),
                new RoundedLineBorder(Theme.col(0xE3E7EB, 0x2A313B), Theme.col(0xE3E7EB, 0x2A313B), 8)));

        JLabel eqTitle = new JLabel("音效 · 均衡器");
        eqTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        eqTitle.setForeground(C_SUB);
        eqTitle.setBorder(new javax.swing.border.CompoundBorder(
                new EmptyBorder(2, 2, 6, 0),
                BorderFactory.createMatteBorder(0, 0, 1, 0, C_BORDER)));

        /* 音效模式：显示当前预设（点击不再弹菜单，预设请在音效台 3.0 里选） */
        JPanel presetRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        presetRow.setBackground(C_PANEL);
        JLabel modeLab = new JLabel("音效模式");
        modeLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        modeLab.setForeground(C_SUB);
        eqModeBtn = new RoundedButton(EQ_PRESET_NAMES[currentPreset], C_PANEL2);
        eqModeBtn.setMargin(new Insets(2, 8, 2, 8));
        eqModeBtn.setPreferredSize(new Dimension(130, 26));
        eqModeBtn.setToolTipText("当前音效模式（只读显示）。切换预设请点「音效台 3.0」");
        presetRow.add(modeLab);
        presetRow.add(eqModeBtn);
        /* 音效台 2.0：单独一行（2.0 主打入口，按钮加长整行） */
        JPanel studioRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 2));
        studioRow.setBackground(C_PANEL);
        eqStudioBtn = new RoundedButton("音效台 3.0", C_ACCENT);
        eqStudioBtn.setMargin(new Insets(2, 10, 2, 10));
        eqStudioBtn.setPreferredSize(new Dimension(300, 28));
        eqStudioBtn.setToolTipText("3.0 专业音效台：10 段均衡器 + 15 套预设 + 环绕/混响/人声增强效果");
        eqStudioBtn.setFollowAccent(true);   /* 跟随主题主色：换肤自动变色 */
        eqStudioBtn.addActionListener(e -> openEqStudio());
        studioRow.add(eqStudioBtn);
        /* 2x2 等宽网格：AI人声+纯伴奏 / 不插电+混音台，全部主题绿实心 */
        JPanel presetRow2 = new JPanel(new GridLayout(2, 2, 6, 6));
        presetRow2.setBackground(C_PANEL);
        vocalBtn = new RoundedButton("AI人声", C_ACCENT);
        vocalBtn.setMargin(new Insets(2, 4, 2, 4));
        vocalBtn.setFollowAccent(true);   /* 跟随主题主色 */
        vocalBtn.setToolTipText("AI 人声分离版；勾选了歌曲时改为批量分离勾选的全部歌曲");
        vocalBtn.addActionListener(e -> {
            if (!checkedPaths.isEmpty()) { batchStartSplit(0); return; }
            toggleVocalMode();
        });
        presetRow2.add(vocalBtn);
        karaBtn = new RoundedButton("纯伴奏", C_ACCENT);
        karaBtn.setMargin(new Insets(2, 4, 2, 4));
        karaBtn.setFollowAccent(true);   /* 跟随主题主色 */
        karaBtn.setToolTipText("纯伴奏（KTV 跟唱）；勾选了歌曲时改为批量分离勾选的全部歌曲");
        karaBtn.addActionListener(e -> {
            if (!checkedPaths.isEmpty()) { batchStartSplit(2); return; }
            toggleKaraokeMode();
        });
        presetRow2.add(karaBtn);
        instBtn = new RoundedButton("不插电", C_ACCENT);
        instBtn.setMargin(new Insets(2, 4, 2, 4));
        instBtn.setToolTipText("不插电版：保留人声+旋律乐器，去掉鼓和贝斯；勾选了歌曲时改为批量分离勾选的全部歌曲");
        instBtn.setFollowAccent(true);   /* 跟随主题主色 */
        instBtn.addActionListener(e -> {
            if (!checkedPaths.isEmpty()) { batchStartSplit(1); return; }
            toggleInstrumentalMode();
        });
        presetRow2.add(instBtn);
        mixBtn = new RoundedButton("混音台", C_ACCENT);
        mixBtn.setMargin(new Insets(2, 4, 2, 4));
        mixBtn.setToolTipText("混音台：把歌拆成 人声/鼓/贝斯/旋律 六轨调音；勾选了歌曲时改为批量分离勾选的全部歌曲（每首首次需 AI 分离）");
        mixBtn.addActionListener(e -> {
            if (!checkedPaths.isEmpty()) { batchStartSplit(3); return; }
            openMixDialog();
        });
        mixBtn.setFollowAccent(true);   /* 跟随主题主色 */
        presetRow2.add(mixBtn);
        /* 音质行：音质按钮 + 变调按钮（4.0.1：变调从大播放页下沉到主界面，方便随手调） */
        JPanel presetRow4 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        presetRow4.setBackground(C_PANEL);
        JLabel qualityLab = new JLabel("音质");
        qualityLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        qualityLab.setForeground(C_SUB);
        qualityBtn = new RoundedButton("音质 自动", C_ACCENT);
        qualityBtn.setMargin(new Insets(2, 6, 2, 6));
        qualityBtn.setPreferredSize(new Dimension(112, 26));
        qualityBtn.setToolTipText("音质档位：HiFi=无损直通 · SQ=超清 · HQ=高品质 · 标准=重补偿。左键=手动切换档位（当前歌）；右键=开/关「切歌自动匹配音质」");
        qualityBtn.setFollowAccent(true);   /* 跟随主题主色 */
        qualityBtn.addActionListener(e -> cycleQuality());
        qualityBtn.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (javax.swing.SwingUtilities.isRightMouseButton(e)) toggleQualityAuto();
            }
        });
        presetRow4.add(qualityLab);
        presetRow4.add(qualityBtn);
        /* 变调按钮（4.0.1 beta 回归主界面）：预设/空间音频收进音效台，变调留在外面随手调 */
        JLabel tpLab = new JLabel("变调");
        tpLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        tpLab.setForeground(C_SUB);
        RoundedButton tpBtnMain = new RoundedButton("变调", C_ACCENT);
        tpBtnMain.setMargin(new Insets(2, 8, 2, 8));
        tpBtnMain.setPreferredSize(new Dimension(88, 26));
        tpBtnMain.setToolTipText("变调：±12 半音调节音高（点开滑杆，松开即应用；播放中调整不打断）");
        tpBtnMain.setFollowAccent(true);   /* 跟随主题主色 */
        tpBtnMain.addActionListener(e -> {
            Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
            showTransposePopup(tpBtnMain, cs);
        });
        presetRow4.add(tpLab);
        presetRow4.add(tpBtnMain);
        /* 4.4 倍速（变速不变调）：0.5×–2.0×，音高不变 */
        JLabel spLab = new JLabel("倍速");
        spLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        spLab.setForeground(C_SUB);
        speedBtn = new RoundedButton("倍速 1.0×", C_ACCENT);
        speedBtn.setMargin(new Insets(2, 4, 2, 4));
        speedBtn.setPreferredSize(new Dimension(74, 26));
        speedBtn.setToolTipText("变速不变调：0.5×–2.0×，音高不变（点开选倍速；首次选某个倍速要生成缓存几秒钟）");
        speedBtn.setFollowAccent(true);
        speedBtn.addActionListener(e -> showSpeedPopup(speedBtn));
        presetRow4.add(spLab);
        presetRow4.add(speedBtn);

        JPanel titleBox = new JPanel(new BorderLayout(0, 4));
        titleBox.setBackground(C_PANEL);
        titleBox.add(eqTitle, BorderLayout.NORTH);
        JPanel presetBox = new JPanel();
        presetBox.setBackground(C_PANEL);
        presetBox.setLayout(new BoxLayout(presetBox, BoxLayout.Y_AXIS));
        presetBox.add(presetRow);
        presetBox.add(studioRow);
        presetBox.add(presetRow2);
        JPanel presetWrap = new JPanel(new BorderLayout(0, 2));
        presetWrap.setBackground(C_PANEL);
        presetWrap.add(presetBox, BorderLayout.NORTH);
        presetWrap.add(presetRow4, BorderLayout.SOUTH);
        titleBox.add(presetWrap, BorderLayout.CENTER);
        eqPanel.add(titleBox, BorderLayout.NORTH);
        applyAiEnabled();   /* 4.0 AI 小5：分离按钮初始状态跟随总开关（批量按钮晚建，批量工具栏构建时再调一次） */
        return eqPanel;
    }

    /* ---------- 2.0 皮肤系统 ---------- */
    /** 主题切换菜单：4 套主题色，选中即全局生效（自绘组件读 Theme 常量自动跟随） */
    private void showThemeMenu(java.awt.Component anchor) {
        JPopupMenu menu = new JPopupMenu();
        for (int i = 0; i < Theme.THEME_NAMES.length; i++) {
            final int idx = i;
            JCheckBoxMenuItem item = new JCheckBoxMenuItem(Theme.THEME_NAMES[i], i == Theme.themeIndex);
            item.addActionListener(e -> {
                Theme.setTheme(idx);
                refreshThemeAll(frame.getContentPane());
                saveState();
                statusLabel.setText("皮肤已切换：" + Theme.THEME_NAMES[idx] + (Theme.dark ? "（深色）" : "（浅色）"));
            });
            menu.add(item);
        }
        menu.show(anchor, 0, anchor.getHeight());
    }

    /** 皮肤切换后刷新整个组件树（自绘组件 paint 读常量自动变色，这里保证全量重绘） */
    /* 整树刷新：按旧色快照把普通组件的背景/前景重映射到新主题色（自绘组件 paint 读 Theme 自动跟随），
     * 再重绘整树。解决「切回浅色后界面不变白」——之前只 repaint 不换色，JPanel 还留着深色时的旧 Color。 */
    /** V4.0 M1：UIManager 全局收敛——系统控件颜色统一跟随设计系统（圆角由自绘组件承担，见 M2） */
    private void applyGlobalLaF() {
        Color bg = Theme.C_PANEL, bg2 = Theme.C_PANEL2, txt = Theme.C_TEXT, sub = Theme.C_SUB;
        Color input = Theme.C_INPUT_BG, sel = Theme.C_SELECT, hdr = Theme.C_HEADER_BG;
        Color trk = Theme.C_SCROLL_TRACK, bd = Theme.C_BORDER, acc = Theme.C_ACCENT;
        UIManager.put("Button.background", bg2);
        UIManager.put("Button.foreground", txt);
        UIManager.put("Button.select", Theme.C_PRESSED);
        UIManager.put("ToggleButton.background", bg2);
        UIManager.put("ToggleButton.foreground", txt);
        UIManager.put("ToggleButton.select", sel);
        UIManager.put("ComboBox.background", input);
        UIManager.put("ComboBox.foreground", txt);
        UIManager.put("ComboBox.selectionBackground", sel);
        UIManager.put("ComboBox.selectionForeground", txt);
        UIManager.put("ComboBox.buttonBackground", bg2);
        UIManager.put("ComboBox.buttonForeground", txt);
        UIManager.put("List.background", input);
        UIManager.put("List.foreground", txt);
        UIManager.put("List.selectionBackground", sel);
        UIManager.put("List.selectionForeground", txt);
        UIManager.put("TextField.background", input);
        UIManager.put("TextField.foreground", txt);
        UIManager.put("TextArea.background", input);
        UIManager.put("TextArea.foreground", txt);
        UIManager.put("FormattedTextField.background", input);
        UIManager.put("FormattedTextField.foreground", txt);
        UIManager.put("PasswordField.background", input);
        UIManager.put("PasswordField.foreground", txt);
        UIManager.put("Spinner.background", input);
        UIManager.put("Spinner.foreground", txt);
        UIManager.put("Panel.background", bg);
        UIManager.put("OptionPane.background", bg);
        UIManager.put("OptionPane.messageForeground", txt);
        UIManager.put("ToolTip.background", bg);
        UIManager.put("ToolTip.foreground", txt);
        UIManager.put("Table.background", bg);
        UIManager.put("Table.foreground", txt);
        UIManager.put("Table.selectionBackground", sel);
        UIManager.put("Table.selectionForeground", txt);
        UIManager.put("Table.gridColor", bd);
        UIManager.put("TableHeader.background", hdr);
        UIManager.put("TableHeader.foreground", sub);
        UIManager.put("TableHeader.cellBorder", BorderFactory.createLineBorder(bd));
        UIManager.put("ScrollPane.background", bg);
        UIManager.put("ScrollBar.thumb", bd);
        UIManager.put("ScrollBar.track", trk);
        UIManager.put("ScrollBar.thumbDarkShadow", bd);
        UIManager.put("ScrollBar.thumbHighlight", Theme.C_HOVER_BORDER);
        UIManager.put("ScrollBar.thumbShadow", Theme.C_HOVER_BORDER);
        UIManager.put("Slider.background", bg);
        UIManager.put("Slider.foreground", acc);
        UIManager.put("Label.background", bg);
        UIManager.put("Label.foreground", txt);
        UIManager.put("TitledBorder.titleColor", sub);
        UIManager.put("SplitPane.background", bg);
        UIManager.put("Viewport.background", bg);
        UIManager.put("ProgressBar.background", bg2);
        UIManager.put("ProgressBar.foreground", acc);
        UIManager.put("CheckBox.background", bg);
        UIManager.put("CheckBox.foreground", txt);
        UIManager.put("RadioButton.background", bg);
        UIManager.put("RadioButton.foreground", txt);
    }

    private void refreshThemeAll(java.awt.Container c) {
        applyGlobalLaF();   /* V4.0 M1：切主题时系统控件同步收敛 */
        /* 弹出菜单全局色跟随当前主题 */
        UIManager.put("PopupMenu.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("MenuItem.background", Theme.col(0xFFFFFF, 0x1E242E));
        UIManager.put("PopupMenu.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        UIManager.put("MenuItem.foreground", Theme.col(0x3A4048, 0xE6ECF2));
        UIManager.put("MenuItem.acceleratorForeground", Theme.col(0x8A93A5, 0x9AA6B5));
        for (java.awt.Component comp : c.getComponents()) {
            if (comp instanceof javax.swing.JComponent) {
                javax.swing.JComponent jc = (javax.swing.JComponent) comp;
                Color nb = Theme.remap(jc.getBackground());
                if (!nb.equals(jc.getBackground())) jc.setBackground(nb);
                Color nf = Theme.remap(jc.getForeground());
                if (!nf.equals(jc.getForeground())) jc.setForeground(nf);
                if (jc instanceof javax.swing.JTable) {
                    javax.swing.JTable t = (javax.swing.JTable) jc;
                    t.setBackground(Theme.remap(t.getBackground()));
                    t.setForeground(Theme.remap(t.getForeground()));
                    t.setSelectionBackground(Theme.remap(t.getSelectionBackground()));
                    t.setSelectionForeground(Theme.remap(t.getSelectionForeground()));
                    t.setGridColor(Theme.remap(t.getGridColor()));
                    /* JTableHeader 不在组件树遍历中：显式跟随主题（深色=深底白字） */
                    javax.swing.table.JTableHeader hdr = t.getTableHeader();
                    if (hdr != null) {
                        hdr.setBackground(Theme.col(0xF2F5F4, 0x222932));
                        hdr.setForeground(Theme.col(0x5A6472, 0xF0F3F8));
                        hdr.repaint();
                    }
                } else if (jc instanceof javax.swing.JMenuBar) {
                    jc.setBackground(Theme.col(0xF1F5F2, 0x13161B));
                } else if (jc instanceof javax.swing.JMenu) {
                    jc.setBackground(Theme.col(0xF1F5F2, 0x13161B));
                    jc.setForeground(Theme.col(0x3A4048, 0xE6ECF2));
                }
            }
            if (comp instanceof java.awt.Container) refreshThemeAll((java.awt.Container) comp);
        }
        /* 导航选中态颜色按新主题重算（竖条/淡主色底/图标色） */
        if (navLocalItem != null) setNavHighlight(currentNav);
        c.repaint();
    }

    /* ---------- 2.0 专业音效台（弹窗）：10 段 EQ + 预设 + 效果模式 ---------- */
    private RoundedButton eqStudioBtn;
    private java.util.List<RoundedButton> eqPresetBtns;   /* 音效台预设按钮（AI 调音自动应用时同步高亮/推子） */
    private java.util.List<RoundedButton> eqFxBtns;       /* 音效台效果模式按钮（同上） */
    private void openEqStudio() {
        final JDialog dlg = new JDialog(frame, "音效台 3.0 · 专业均衡器", false);
        dlg.setLayout(new BorderLayout(8, 8));
        JPanel body = new JPanel(new BorderLayout(10, 10));
        body.setBorder(new EmptyBorder(14, 16, 10, 16));
        body.setBackground(Theme.col(0xF7F9FA, 0x1B1D21));

        /* 顶部：10 段 EQ 滑杆行 */
        JPanel eqRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        eqRow.setOpaque(false);
        for (int i = 0; i < 10; i++) {
            final int band = i;
            JPanel one = new JPanel(new BorderLayout(0, 3));
            one.setOpaque(false);
            JSlider sl = new JSlider(-12, 12,
                    (currentPreset >= 0 && currentPreset < EQ_PRESETS.length) ? EQ_PRESETS[currentPreset][i] : 0);
            sl.setOrientation(SwingConstants.VERTICAL);
            sl.setPreferredSize(new Dimension(34, 150));
            sl.setOpaque(false);
            sl.setUI(new ModernSliderUI(sl, false));
            sl.setToolTipText(EQ_NAMES[i] + " Hz  ±12dB");
            sl.addChangeListener(e -> {
                if (!sl.getValueIsAdjusting() && AudioEngine.AVAILABLE) {
                    AudioEngine.setEQ(band, Math.max(-12, Math.min(12, sl.getValue() + qualityEQ[band] + vocalChainEQ[band])));
                    syncMixEqFromMain();   /* 4.0.1：音效台手动拖 EQ → 混音台推子跟随 */
                }
            });
            JLabel lab = new JLabel(EQ_NAMES[i], SwingConstants.CENTER);
            lab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            lab.setForeground(C_SUB);
            JLabel db = new JLabel("0", SwingConstants.CENTER);
            db.setFont(new Font("Consolas", Font.PLAIN, 10));
            db.setForeground(C_SUB);
            sl.addChangeListener(e -> db.setText(String.valueOf(sl.getValue())));
            one.add(sl, BorderLayout.CENTER);
            one.add(db, BorderLayout.NORTH);
            one.add(lab, BorderLayout.SOUTH);
            eqRow.add(one);
            eqSliders[i] = sl;
        }
        body.add(eqRow, BorderLayout.NORTH);

        /* 中部：15 个预设按钮网格 */
        JPanel presetGrid = new JPanel(new GridLayout(3, 5, 6, 6));
        presetGrid.setOpaque(false);
        java.util.List<RoundedButton> presetBtns = eqPresetBtns = new java.util.ArrayList<>();
        for (int i = 0; i < EQ_PRESET_NAMES.length; i++) {
            final int preset = i;
            RoundedButton b = new RoundedButton(EQ_PRESET_NAMES[i], C_PANEL2);
            b.setMargin(new Insets(4, 4, 4, 4));
            b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            b.setPreferredSize(new Dimension(92, 30));
            b.setOn(i == currentPreset);
            b.addActionListener(e -> {
                applyPreset(preset);
                /* 即时刷新高亮：点谁谁亮、其余复位（修复：原循环为空，要重开对话框才高亮） */
                for (int k = 0; k < presetBtns.size(); k++) presetBtns.get(k).setOn(k == preset);
            });
            presetBtns.add(b);
            presetGrid.add(b);
        }
        body.add(presetGrid, BorderLayout.CENTER);

        /* 底部：效果模式（环绕/混响/人声增强/杜比/去伴奏/关）+ 4.0.1 beta 变调/智能音效/空间音频 */
        JPanel fxRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        fxRow.setOpaque(false);
        JLabel fxLab = new JLabel("效果模式");
        fxLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        fxLab.setForeground(C_SUB);
        fxRow.add(fxLab);
        String[] fxNames = {"关闭", "环绕", "人声增强", "混响", "杜比", "去伴奏", "黑胶", "磁带", "电子管", "虚拟环绕"};
        int[] fxCodes = {0, 2, 4, 5, 6, 7, 8, 9, 10, 11};
        java.util.List<RoundedButton> fxBtns = eqFxBtns = new java.util.ArrayList<>();   /* 4.0.3：效果按钮即时高亮（修复：原无 setOn 刷新，点谁都不亮） */
        for (int k = 0; k < fxNames.length; k++) {
            final int code = fxCodes[k];
            final String fxName = fxNames[k];
            RoundedButton fb = new RoundedButton(fxNames[k], C_PANEL2);
            fb.setOn(fxCodes[k] == currentFxCode);   /* 4.0.3：打开对话框即高亮当前效果模式 */
            fb.setMargin(new Insets(2, 10, 2, 10));
            fb.setPreferredSize(new Dimension(86, 26));
            fb.addActionListener(e -> {
                /* 效果按钮联动对应 EQ 曲线：推子跟着动，用户一眼看到效果（环绕/混响/杜比/人声增强/去伴奏都有特征曲线） */
                currentFxCode = code;   /* 4.0.3：记录当前效果模式，用于即时高亮 */
                if (code == 0) {
                    if (AudioEngine.AVAILABLE) AudioEngine.setEffect(0);
                    statusLabel.setText("音效模式：关闭（EQ 保持当前）");
                } else {
                    if (code == 5) {   /* 旧开关型混响与专业混响台互斥，避免两路混响叠加 */
                        revOn = false;
                        applyReverbParams();
                        saveState();
                    }
                    int presetIdx = -1;
                    for (int p = 0; p < EQ_PRESET_EFFECTS.length; p++) {
                        if (EQ_PRESET_EFFECTS[p] == code) { presetIdx = p; break; }
                    }
                    if (presetIdx >= 0) applyPreset(presetIdx);
                    else if (AudioEngine.AVAILABLE) AudioEngine.setEffect(code);
                    statusLabel.setText("音效模式：" + fxName);
                }
                /* 4.0.3：即时刷新高亮——点谁谁亮、其余复位 */
                for (int k2 = 0; k2 < fxBtns.size(); k2++) fxBtns.get(k2).setOn(fxCodes[k2] == currentFxCode);
            });
            fxBtns.add(fb);
            fxRow.add(fb);
        }
        JPanel southBox = new JPanel();
        southBox.setOpaque(false);
        southBox.setLayout(new BoxLayout(southBox, BoxLayout.Y_AXIS));
        southBox.add(fxRow);
        /* 空间音频档位（4.0.1 beta）：四档一键，高亮当前档位 */
        JPanel spaceRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        spaceRow.setOpaque(false);
        JLabel spLab2 = new JLabel("空间音频");
        spLab2.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        spLab2.setForeground(C_SUB);
        spaceRow.add(spLab2);
        java.util.List<RoundedButton> spaceBtns = new java.util.ArrayList<>();
        for (int i = 0; i < SPACE_NAMES.length; i++) {
            final int idx = i;
            RoundedButton sb = new RoundedButton(SPACE_NAMES[i], C_PANEL2);
            sb.setMargin(new Insets(2, 10, 2, 10));
            sb.setPreferredSize(new Dimension(88, 26));
            sb.setToolTipText(i == 1 ? "虚拟声场：环绕展宽+EQ 拉开空间感" : i == 2 ? "环境混响：混响+EQ 营造空间回响" : i == 3 ? "3D环绕：杜比风格重低音+环绕" : "关闭空间音频");
            sb.setOn(i == spaceMode);
            sb.addActionListener(e -> {
                spaceMode = idx;
                applySpaceMode();
                saveState();
                for (int k2 = 0; k2 < spaceBtns.size(); k2++) spaceBtns.get(k2).setOn(k2 == spaceMode);
            });
            spaceBtns.add(sb);
            spaceRow.add(sb);
        }
        southBox.add(spaceRow);
        /* 变调滑杆（横向 ±12，松手防抖应用）+ 智能音效开关 */
        JPanel tpRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        tpRow.setOpaque(false);
        JLabel tpLab2 = new JLabel("变调");
        tpLab2.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        tpLab2.setForeground(C_SUB);
        tpRow.add(tpLab2);
        final JLabel tpVal = new JLabel((ktvTranspose > 0 ? "+" : "") + ktvTranspose + " key", SwingConstants.CENTER);
        tpVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        tpVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        tpRow.add(tpVal);
        JSlider tpSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, -12, 12, ktvTranspose);
        tpSlider.setOpaque(false);
        tpSlider.setPreferredSize(new Dimension(230, 22));
        tpSlider.setUI(new RoundSliderUI(tpSlider));
        tpSlider.addChangeListener(e -> {
            int v = tpSlider.getValue();
            tpVal.setText((v > 0 ? "+" : "") + v + " key");
            if (tpSlider.getValueIsAdjusting()) return;
            ktvTranspose = v;
            /* 实时变调：直接调 C 内核 DSP */
            try {
                boolean ok = audio.player.AudioEngine.AVAILABLE;
                if (ok) {
                    audio.player.AudioEngine.setPitch(v);
                    statusLabel.setText("实时变调：" + (v > 0 ? "+" : "") + v + " key");
                } else {
                    statusLabel.setText("实时变调未生效：AudioEngine.AVAILABLE=false");
                }
            } catch (Throwable t) {
                statusLabel.setText("实时变调异常：" + t.getClass().getSimpleName() + " " + t.getMessage());
            }
        });
        tpRow.add(tpSlider);
        southBox.add(tpRow);
        JPanel smartRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        smartRow.setOpaque(false);
        JLabel sfLab2 = new JLabel("AI 调音");
        sfLab2.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        sfLab2.setForeground(C_SUB);
        smartRow.add(sfLab2);
        RoundedButton smartToggle = new RoundedButton(smartFxOn ? "AI 调音 开" : "AI 调音 关", C_PANEL2);
        smartToggle.setMargin(new Insets(2, 10, 2, 10));
        smartToggle.setPreferredSize(new Dimension(120, 26));
        smartToggle.setToolTipText("AI 自动调音：切歌后自动分析频谱（低频/中频/高频能量），缺什么补什么自动匹配音效+EQ，频谱未算出时先按 BPM 兜底");
        smartToggle.setOn(smartFxOn);
        smartToggle.addActionListener(e -> {
            toggleSmartFx();
            smartToggle.setText(smartFxOn ? "AI 调音 开" : "AI 调音 关");
            smartToggle.setOn(smartFxOn);
        });
        smartRow.add(smartToggle);
        southBox.add(smartRow);
        /* 动态音质均衡（Bose Active EQ 路线）：音量越小自动补低频/高频，小声听也均衡清晰 */
        JPanel dynRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        dynRow.setOpaque(false);
        JLabel dynLab2 = new JLabel("动态均衡");
        dynLab2.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        dynLab2.setForeground(C_SUB);
        dynRow.add(dynLab2);
        RoundedButton dynToggle = new RoundedButton(dynEqOn ? "动态均衡 开" : "动态均衡 关", C_PANEL2);
        dynToggle.setMargin(new Insets(2, 10, 2, 10));
        dynToggle.setPreferredSize(new Dimension(120, 26));
        dynToggle.setToolTipText("动态音质均衡（Bose Active EQ 思路）：音量越小自动补低频/高频，小声听也均衡清晰。点击开/关");
        dynToggle.setOn(dynEqOn);
        dynToggle.addActionListener(e -> {
            dynEqOn = !dynEqOn;
            dynToggle.setText(dynEqOn ? "动态均衡 开" : "动态均衡 关");
            dynToggle.setOn(dynEqOn);
            recalcDynEq();
            refreshQualityEq();
            pushEQToEngine();
            statusLabel.setText(dynEqOn ? "动态均衡已开启：小音量自动补低频高频" : "动态均衡已关闭");
        });
        dynRow.add(dynToggle);
        southBox.add(dynRow);
        /* 人声/伴奏平衡推子：0=纯伴奏（KTV 跟唱）50=平衡原声 100=纯人声；走 vocal/inst 分离缓存混音，与 EQ 人声预设联动 */
        JPanel vbRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        vbRow.setOpaque(false);
        JLabel vbLab = new JLabel("人声伴奏");
        vbLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        vbLab.setForeground(C_SUB);
        vbRow.add(vbLab);
        JLabel vbLeft = new JLabel("伴奏");
        vbLeft.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        vbLeft.setForeground(C_SUB);
        vbRow.add(vbLeft);
        final JLabel vbVal = new JLabel(mixStatus(vocalBoostPct), SwingConstants.CENTER);
        vbVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        vbVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        final JSlider vbSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, vocalBoostPct);
        vbSlider.setOpaque(false);
        vbSlider.setPreferredSize(new Dimension(150, 22));
        final RoundSliderUI vbUi = new RoundSliderUI(vbSlider);
        vbUi.centered = true;   /* 伴奏—人声平衡：中点中性，从中间向左/右起填色 */
        vbSlider.setUI(vbUi);
        vbSlider.setToolTipText("左端纯伴奏（KTV 跟唱）· 中间平衡原声 · 右端纯人声；需先 AI 分离出人声轨和伴奏轨");
        vbSlider.addChangeListener(e -> {
            int v = vbSlider.getValue();
            vbVal.setText(mixStatus(v));
            if (vbSlider.getValueIsAdjusting()) return;
            if (vocalBoostTimer != null) { vocalBoostTimer.stop(); vocalBoostTimer = null; }
            vocalBoostTimer = new javax.swing.Timer(600, ev -> { vocalBoostTimer = null; applyVocalBoost(v); });
            vocalBoostTimer.setRepeats(false);
            vocalBoostTimer.start();
        });
        vbRow.add(vbSlider);
        JLabel vbRight = new JLabel("人声");
        vbRight.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        vbRight.setForeground(C_SUB);
        vbRow.add(vbRight);
        vbRow.add(vbVal);
        southBox.add(vbRow);
        /* HiFi 比特直通 + 自动码率（4.2 大功能1）：开启旁路 EQ/空间/混响/响度/智能音效/平衡染色，原生规格播放；关闭恢复原设置 */
        JPanel hifiRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        hifiRow.setOpaque(false);
        JLabel hifiLab = new JLabel("HiFi");
        hifiLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        hifiLab.setForeground(C_SUB);
        hifiRow.add(hifiLab);
        hifiBtn = new RoundedButton(hifiOn ? "直通 开" : "直通 关", C_PANEL2);
        hifiBtn.setMargin(new Insets(2, 10, 2, 10));
        hifiBtn.setPreferredSize(new Dimension(96, 26));
        hifiBtn.setToolTipText("HiFi 比特直通：一键旁路 EQ/环绕/混响/响度补偿/智能音效/人声伴奏平衡，按原生规格不染色播放；关闭后恢复你原来的音效设置（非独占输出）。");
        hifiBtn.setOn(hifiOn);
        hifiBtn.addActionListener(e -> setHifiDirect(!hifiOn));
        hifiRow.add(hifiBtn);
        hifiSpecLab = new JLabel("—", SwingConstants.CENTER);
        hifiSpecLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        hifiSpecLab.setForeground(C_TEXT);
        hifiSpecLab.setToolTipText("自动探测当前曲目的真实码率 / 采样率 / 位深（切歌自动刷新）");
        hifiRow.add(hifiSpecLab);
        southBox.add(hifiRow);
        /* 4.2 大功能3：实时母带总线——每首歌常驻过一遍多段压缩 + 声场加宽 + 软限幅，三档强度 */
        JPanel rtMasterRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        rtMasterRow.setOpaque(false);
        JLabel rtLab = new JLabel("母带");
        rtLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        rtLab.setForeground(C_SUB);
        rtMasterRow.add(rtLab);
        rtMasterBtn = new RoundedButton(rtMasterName(), C_PANEL2);
        rtMasterBtn.setMargin(new Insets(2, 10, 2, 10));
        rtMasterBtn.setPreferredSize(new Dimension(134, 26));
        rtMasterBtn.setToolTipText("实时母带总线：低/中/高三段各自压缩 + 声场加宽 + 软限幅，每首歌播放时轻量过一遍母带链路（关/轻/中/强/中国风，点击循环切换）");
        rtMasterBtn.setOn(rtMasterLevel > 0);
        rtMasterBtn.addActionListener(e -> {
            rtMasterLevel = (rtMasterLevel + 1) % 5;
            applyRealtimeMaster(true);
        });
        rtMasterRow.add(rtMasterBtn);
        southBox.add(rtMasterRow);
        /* 4.2 大功能2：人声打磨链入口（齿音消除 / 通透激励 / 口水音抑制，独立面板细调） */
        JPanel vcRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        vcRow.setOpaque(false);
        JLabel vcLab = new JLabel("人声打磨");
        vcLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        vcLab.setForeground(C_SUB);
        vcRow.add(vcLab);
        vcEntryBtn = new RoundedButton(vcOn ? "打磨 开" : "打磨 关", C_PANEL2);
        vcEntryBtn.setMargin(new Insets(2, 10, 2, 10));
        vcEntryBtn.setPreferredSize(new Dimension(110, 26));
        vcEntryBtn.setToolTipText("人声打磨链：齿音消除、通透激励、口水音抑制三件套，打开独立面板细调");
        vcEntryBtn.setOn(vcOn);
        vcEntryBtn.addActionListener(e -> openVocalChain());
        vcRow.add(vcEntryBtn);
        southBox.add(vcRow);
        /* 4.1.4：专业混响台入口（独立空间氛围面板） */
        JPanel revEntryRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
        revEntryRow.setOpaque(false);
        RoundedButton revEntry = new RoundedButton("专业混响台", C_ACCENT);
        revEntry.setMargin(new Insets(3, 16, 3, 16));
        revEntry.setPreferredSize(new Dimension(140, 28));
        revEntry.setToolTipText("房间 / 大厅 / 板式 / 弹簧 / 教堂五种空间，干湿比、预延迟、衰减、阻尼自由调");
        revEntry.addActionListener(e -> openReverbStudio());
        revEntryRow.add(revEntry);
        /* 4.2：音效台一键母带（自动分析+自动调参+自动试听，不用进母带窗口） */
        RoundedButton quickMasterBtn = new RoundedButton("一键母带", new Color(0x4CAF50));
        quickMasterBtn.setMargin(new Insets(3, 16, 3, 16));
        quickMasterBtn.setPreferredSize(new Dimension(140, 28));
        quickMasterBtn.setToolTipText("自动分析响度/峰值/声场宽度，自动多段压缩+立体声增强并试听（导出请到母带窗口）");
        quickMasterBtn.addActionListener(e -> {
            if (currentIndex < 0 || songs.isEmpty()) { statusLabel.setText("请先选择一首歌曲"); return; }
            Song s = songs.get(currentIndex);
            File src = new File(s.path);
            if (!src.exists()) { statusLabel.setText("找不到音频文件"); return; }
            quickMasterBtn.setEnabled(false);
            statusLabel.setText("一键母带处理中…（分析+多段压缩+立体声增强+响度标准化，请稍候）");
            new SwingWorker<MasteringEngine.MasterResult, Void>() {
                private double autoWidth = 1.0;
                private boolean usedAiAdvice = false;
                @Override protected MasteringEngine.MasterResult doInBackground() throws Exception {
                    File wav = ensureWavForMaster(src);
                    double targetLufs = -14, peakCeil = -1.0, ratio = 4.0, thresh = -16.0;
                    double[] adv = aiMasterAdvice.get(s.path);
                    if (adv != null) {
                        /* AI 频谱分析已顺带算好母带建议：直接套用，省一次完整测量（按这首歌定制） */
                        targetLufs = adv[0]; peakCeil = adv[1]; ratio = adv[2]; thresh = adv[3]; autoWidth = adv[4];
                        usedAiAdvice = true;
                    } else {
                        int[] srA = new int[1];
                        float[][] data = MasteringEngine.readWav(wav, srA);
                        double lufs = MasteringEngine.measureLUFS(data, srA[0]);
                        double peak = MasteringEngine.peakDb(data);
                        /* 自动推荐参数 */
                        if (lufs > -8) { ratio = 2.0; thresh = -18.0; targetLufs = -12; }
                        else if (lufs < -18) { ratio = 8.0; thresh = -12.0; targetLufs = -14; }
                        if (peak > -0.5) peakCeil = -0.8;
                        else if (peak < -3) peakCeil = -1.5;
                        /* 4.2：自动声场宽度——测 mid/side 能量比，声场偏窄就自动拉宽（多段压缩始终开启） */
                        double w = MasteringEngine.measureWidth(data);
                        autoWidth = 1.0;
                        if (w > 0.02 && w < 0.2) autoWidth = Math.max(1.05, Math.min(1.5, 0.24 / w));
                    }
                    return MasteringEngine.master(wav, targetLufs, peakCeil, ratio, thresh, autoWidth, true);
                }
                @Override protected void done() {
                    quickMasterBtn.setEnabled(true);
                    try {
                        MasteringEngine.MasterResult mr = get();
                        File tmp = new File(System.getProperty("java.io.tmpdir"), "lingjing_quick_master.wav");
                        MasteringEngine.writeWav16(tmp, mr.data, mr.sampleRate);
                        masterPreviewFile = tmp;
                        long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : 0;
                        masterABPos = Math.max(0, pos);
                        if (AudioEngine.AVAILABLE) {
                            AudioEngine.play(tmp.getAbsolutePath());
                            if (masterABPos > 0) seekAfterPlay(masterABPos);
                        }
                        masterPreviewIsCurrent = true;
                        statusLabel.setText(String.format("一键母带完成：%.1f → %.1f LUFS，增益 %.1f dB，多段压缩✓ 声场 %.2fx%s（正在试听，导出请到母带窗口）",
                                mr.lufsIn, mr.lufsOut, mr.gainAppliedDb, autoWidth, usedAiAdvice ? "，AI 频谱参数" : ""));
                    } catch (Exception ex) {
                        statusLabel.setText("一键母带失败：" + ex.getMessage());
                    }
                }
            }.execute();
        });
        revEntryRow.add(quickMasterBtn);
        southBox.add(revEntryRow);
        body.add(southBox, BorderLayout.SOUTH);

        dlg.add(body, BorderLayout.CENTER);
        dlg.pack();
        dlg.setLocationRelativeTo(frame);
        updateHifiSpecLabel();   /* 打开音效台即自动爬取当前曲目真实码率/采样率/位深 */
        dlg.setVisible(true);
    }

    /* ---------- 4.1.4 专业混响台（独立弹窗：5 种空间预设 + 干湿比/预延迟/衰减/阻尼） ---------- */
    /** 把当前混响参数下发到 C 内核 */
    private void applyReverbParams() {
        if (!AudioEngine.AVAILABLE) return;
        double wet = Math.max(0, Math.min(100, revWetPct)) / 100.0;
        double damp = Math.max(0, Math.min(100, revDampPct)) / 100.0;
        /* 新旧混响通路互斥：开专业混响时关掉旧「混响」效果按钮，避免两路混响叠加浑浊 */
        if (revOn) AudioEngine.setEffect(0);
        AudioEngine.setReverb(revOn ? 1 : 0, revMode, wet, revPreMs, revDecaySec, damp);
    }

    /* ==================== 4.2 人声打磨链（齿音消除 + 通透激励 + 口水音抑制） ==================== */
    /* 频段锚点：band 0=31.5 1=63 2=125 3=250 4=500 5=1k 6=2k 7=4k 8=8k 9=16k */
    /** 按三档强度重算打磨链对十段 EQ 的附加偏移；关闭时全 0。偏移叠加在用户手动 EQ 与音质补偿之上 */
    private void computeVocalChainEQ() {
        java.util.Arrays.fill(vocalChainEQ, 0);
        if (!vcOn) return;
        vocalChainEQ[8] -= Math.round(vcDeEsser * 0.06f);   /* 齿音消除：压 8kHz，最多 -6dB */
        vocalChainEQ[7] -= Math.round(vcDeEsser * 0.02f);   /* 齿音消除：轻压 4kHz，最多 -2dB */
        vocalChainEQ[9] += Math.round(vcExciter * 0.05f);    /* 通透激励：抬 16kHz，最多 +5dB */
        vocalChainEQ[7] += Math.round(vcExciter * 0.02f);    /* 通透激励：4kHz 提亮，最多 +2dB */
        vocalChainEQ[9] -= Math.round(vcMouth * 0.06f);      /* 口水音/呼吸音：压 16kHz，最多 -6dB */
        for (int i = 0; i < 10; i++)
            vocalChainEQ[i] = Math.max(-12, Math.min(12, vocalChainEQ[i]));
    }

    /** 重算偏移并把全量 EQ（手动 + 音质补偿 + 打磨链）下发内核，同步入口按钮状态并持久化 */
    private void applyVocalChain() {
        computeVocalChainEQ();
        pushEQToEngine();
        if (vcEntryBtn != null) {
            vcEntryBtn.setText(vcOn ? "打磨 开" : "打磨 关");
            vcEntryBtn.setOn(vcOn);
        }
        saveState();
    }

    /** 4.2 人声打磨链独立面板：总开关 + 齿音消除 / 通透激励 / 口水音抑制三滑杆 */
    private void openVocalChain() {
        final JDialog dlg = new JDialog(frame, "人声打磨链 · 人声净化与提亮", false);
        dlg.setLayout(new BorderLayout(8, 8));
        JPanel body = new JPanel(new BorderLayout(10, 10));
        body.setBorder(new EmptyBorder(16, 18, 12, 18));
        body.setBackground(Theme.col(0xF7F9FA, 0x1B1D21));
        /* 总开关按钮：先实例化，供上方滑杆监听同步亮灭状态 */
        final RoundedButton vcToggle = new RoundedButton(vcOn ? "打磨 开" : "打磨 关", C_PANEL2);
        vcToggle.setMargin(new Insets(3, 14, 3, 14));
        vcToggle.setPreferredSize(new Dimension(110, 30));
        vcToggle.setOn(vcOn);

        JPanel sliders = new JPanel();
        sliders.setOpaque(false);
        sliders.setLayout(new BoxLayout(sliders, BoxLayout.Y_AXIS));

        /* 齿音消除 0~100%：压 8kHz 刺耳 s/sh */
        JPanel deRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        deRow.setOpaque(false);
        JLabel deLab = new JLabel("齿音消除");
        deLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        deLab.setForeground(C_SUB);
        deLab.setPreferredSize(new Dimension(72, 22));
        final JLabel deVal = new JLabel(vcDeEsser + "%", SwingConstants.CENTER);
        deVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        deVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        deVal.setPreferredSize(new Dimension(56, 22));
        JSlider deSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, vcDeEsser);
        deSlider.setOpaque(false);
        deSlider.setPreferredSize(new Dimension(260, 24));
        deSlider.setUI(new RoundSliderUI(deSlider));
        deSlider.setToolTipText("压低刺耳的 s / sh 齿音（约 8kHz），数值越大齿音越柔和");
        deSlider.addChangeListener(e -> {
            int v = deSlider.getValue();
            deVal.setText(v + "%");
            if (deSlider.getValueIsAdjusting()) return;
            vcDeEsser = v;
            vcOn = true;
            applyVocalChain();
            vcToggle.setText("打磨 开"); vcToggle.setOn(true);
        });
        deRow.add(deLab); deRow.add(deSlider); deRow.add(deVal);
        sliders.add(deRow);

        /* 通透激励 0~100%：抬 16kHz 高频谐波，人声更亮 */
        JPanel exRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        exRow.setOpaque(false);
        JLabel exLab = new JLabel("通透激励");
        exLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        exLab.setForeground(C_SUB);
        exLab.setPreferredSize(new Dimension(72, 22));
        final JLabel exVal = new JLabel(vcExciter + "%", SwingConstants.CENTER);
        exVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        exVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        exVal.setPreferredSize(new Dimension(56, 22));
        JSlider exSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, vcExciter);
        exSlider.setOpaque(false);
        exSlider.setPreferredSize(new Dimension(260, 24));
        exSlider.setUI(new RoundSliderUI(exSlider));
        exSlider.setToolTipText("提升高频谐波与空气感，人声更通透明亮；过高会显毛刺");
        exSlider.addChangeListener(e -> {
            int v = exSlider.getValue();
            exVal.setText(v + "%");
            if (exSlider.getValueIsAdjusting()) return;
            vcExciter = v;
            vcOn = true;
            applyVocalChain();
            vcToggle.setText("打磨 开"); vcToggle.setOn(true);
        });
        exRow.add(exLab); exRow.add(exSlider); exRow.add(exVal);
        sliders.add(exRow);

        /* 口水音抑制 0~100%：压 16kHz 擦嘴 / 呼吸 / 口水气泡 */
        JPanel moRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        moRow.setOpaque(false);
        JLabel moLab = new JLabel("口水音抑制");
        moLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        moLab.setForeground(C_SUB);
        moLab.setPreferredSize(new Dimension(72, 22));
        final JLabel moVal = new JLabel(vcMouth + "%", SwingConstants.CENTER);
        moVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        moVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        moVal.setPreferredSize(new Dimension(56, 22));
        JSlider moSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, vcMouth);
        moSlider.setOpaque(false);
        moSlider.setPreferredSize(new Dimension(260, 24));
        moSlider.setUI(new RoundSliderUI(moSlider));
        moSlider.setToolTipText("压低擦嘴、呼吸、口水气泡等超高频细碎声响（约 16kHz）");
        moSlider.addChangeListener(e -> {
            int v = moSlider.getValue();
            moVal.setText(v + "%");
            if (moSlider.getValueIsAdjusting()) return;
            vcMouth = v;
            vcOn = true;
            applyVocalChain();
            vcToggle.setText("打磨 开"); vcToggle.setOn(true);
        });
        moRow.add(moLab); moRow.add(moSlider); moRow.add(moVal);
        sliders.add(moRow);

        body.add(sliders, BorderLayout.CENTER);

        /* 底部：总开关 + 关闭 */
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 4));
        bottom.setOpaque(false);
        vcToggle.addActionListener(e -> {
            vcOn = !vcOn;
            vcToggle.setText(vcOn ? "打磨 开" : "打磨 关");
            vcToggle.setOn(vcOn);
            applyVocalChain();
            statusLabel.setText(vcOn ? "人声打磨链已开启" : "人声打磨链已关闭");
        });
        RoundedButton closeBtn = new RoundedButton("关闭", C_ACCENT);
        closeBtn.setMargin(new Insets(3, 14, 3, 14));
        closeBtn.setPreferredSize(new Dimension(90, 30));
        closeBtn.addActionListener(e -> dlg.dispose());
        bottom.add(vcToggle);
        bottom.add(closeBtn);
        body.add(bottom, BorderLayout.SOUTH);

        dlg.add(body, BorderLayout.CENTER);
        dlg.pack();
        dlg.setLocationRelativeTo(frame);
        dlg.setVisible(true);
    }

    /** 套用空间预设并立即生效 */
    private void applyRevPreset(int m) {
        revMode = m;
        int[] p = REV_PRESETS[m];
        revWetPct = p[0];
        revPreMs = p[1];
        revDecaySec = p[2] / 100.0;
        revDampPct = p[3];
        revOn = true;
        applyReverbParams();
        saveState();
    }

    private void openReverbStudio() {
        final JDialog dlg = new JDialog(frame, "专业混响台 · 空间氛围", false);
        dlg.setLayout(new BorderLayout(8, 8));
        JPanel body = new JPanel(new BorderLayout(10, 10));
        body.setBorder(new EmptyBorder(16, 18, 12, 18));
        body.setBackground(Theme.col(0xF7F9FA, 0x1B1D21));

        /* 顶部：5 种空间预设 */
        JPanel presetRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        presetRow.setOpaque(false);
        JLabel pLab = new JLabel("空间预设");
        pLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        pLab.setForeground(C_SUB);
        presetRow.add(pLab);
        java.util.List<RoundedButton> presetBtns = new java.util.ArrayList<>();
        for (int i = 0; i < REV_NAMES.length; i++) {
            final int m = i;
            RoundedButton pb = new RoundedButton(REV_NAMES[i], C_PANEL2);
            pb.setMargin(new Insets(3, 12, 3, 12));
            pb.setPreferredSize(new Dimension(84, 28));
            pb.setOn(revOn && revMode == m);
            pb.addActionListener(e -> {
                applyRevPreset(m);
                for (int k = 0; k < presetBtns.size(); k++)
                    presetBtns.get(k).setOn(revOn && revMode == k);
                statusLabel.setText("混响预设：" + REV_NAMES[m]);
            });
            presetBtns.add(pb);
            presetRow.add(pb);
        }
        body.add(presetRow, BorderLayout.NORTH);

        /* 中部：4 条参数滑杆 */
        JPanel sliders = new JPanel();
        sliders.setOpaque(false);
        sliders.setLayout(new BoxLayout(sliders, BoxLayout.Y_AXIS));

        /* 干湿比 0~100% */
        JPanel wetRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        wetRow.setOpaque(false);
        JLabel wetLab = new JLabel("干湿比");
        wetLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        wetLab.setForeground(C_SUB);
        wetLab.setPreferredSize(new Dimension(64, 22));
        final JLabel wetVal = new JLabel(revWetPct + "%", SwingConstants.CENTER);
        wetVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        wetVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        wetVal.setPreferredSize(new Dimension(56, 22));
        JSlider wetSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, revWetPct);
        wetSlider.setOpaque(false);
        wetSlider.setPreferredSize(new Dimension(260, 24));
        wetSlider.setUI(new RoundSliderUI(wetSlider));
        wetSlider.setToolTipText("湿声占比：0=干声无混响，100=几乎全混响");
        wetSlider.addChangeListener(e -> {
            int v = wetSlider.getValue();
            wetVal.setText(v + "%");
            if (wetSlider.getValueIsAdjusting()) return;
            revWetPct = v;
            revOn = true;
            applyReverbParams();
            saveState();
        });
        wetRow.add(wetLab); wetRow.add(wetSlider); wetRow.add(wetVal);
        sliders.add(wetRow);

        /* 预延迟 0~80ms */
        JPanel preRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        preRow.setOpaque(false);
        JLabel preLab = new JLabel("预延迟");
        preLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        preLab.setForeground(C_SUB);
        preLab.setPreferredSize(new Dimension(64, 22));
        final JLabel preVal = new JLabel(revPreMs + " ms", SwingConstants.CENTER);
        preVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        preVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        preVal.setPreferredSize(new Dimension(56, 22));
        JSlider preSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 80, revPreMs);
        preSlider.setOpaque(false);
        preSlider.setPreferredSize(new Dimension(260, 24));
        preSlider.setUI(new RoundSliderUI(preSlider));
        preSlider.setToolTipText("混响晚于干声出现的时间：数值越大越能听清原始人声");
        preSlider.addChangeListener(e -> {
            int v = preSlider.getValue();
            preVal.setText(v + " ms");
            if (preSlider.getValueIsAdjusting()) return;
            revPreMs = v;
            revOn = true;
            applyReverbParams();
            saveState();
        });
        preRow.add(preLab); preRow.add(preSlider); preRow.add(preVal);
        sliders.add(preRow);

        /* 衰减 0.3~8.0s（滑杆 3~80，÷10） */
        JPanel decRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        decRow.setOpaque(false);
        JLabel decLab = new JLabel("衰减时间");
        decLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        decLab.setForeground(C_SUB);
        decLab.setPreferredSize(new Dimension(64, 22));
        final JLabel decVal = new JLabel(String.format("%.1f s", revDecaySec), SwingConstants.CENTER);
        decVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        decVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        decVal.setPreferredSize(new Dimension(56, 22));
        JSlider decSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 3, 80, (int) Math.round(revDecaySec * 10));
        decSlider.setOpaque(false);
        decSlider.setPreferredSize(new Dimension(260, 24));
        decSlider.setUI(new RoundSliderUI(decSlider));
        decSlider.setToolTipText("混响尾音长度：0.3s 短促，8s 绵长教堂感");
        decSlider.addChangeListener(e -> {
            double v = decSlider.getValue() / 10.0;
            decVal.setText(String.format("%.1f s", v));
            if (decSlider.getValueIsAdjusting()) return;
            revDecaySec = v;
            revOn = true;
            applyReverbParams();
            saveState();
        });
        decRow.add(decLab); decRow.add(decSlider); decRow.add(decVal);
        sliders.add(decRow);

        /* 高频阻尼 0~100% */
        JPanel dampRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        dampRow.setOpaque(false);
        JLabel dampLab = new JLabel("高频阻尼");
        dampLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        dampLab.setForeground(C_SUB);
        dampLab.setPreferredSize(new Dimension(64, 22));
        final JLabel dampVal = new JLabel(revDampPct + "%", SwingConstants.CENTER);
        dampVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        dampVal.setForeground(new Color(0xFF, 0xD1, 0x66));
        dampVal.setPreferredSize(new Dimension(56, 22));
        JSlider dampSlider = new JSlider(javax.swing.SwingConstants.HORIZONTAL, 0, 100, revDampPct);
        dampSlider.setOpaque(false);
        dampSlider.setPreferredSize(new Dimension(260, 24));
        dampSlider.setUI(new RoundSliderUI(dampSlider));
        dampSlider.setToolTipText("吸收混响高频：0=明亮清脆，100=温润朦胧");
        dampSlider.addChangeListener(e -> {
            int v = dampSlider.getValue();
            dampVal.setText(v + "%");
            if (dampSlider.getValueIsAdjusting()) return;
            revDampPct = v;
            revOn = true;
            applyReverbParams();
            saveState();
        });
        dampRow.add(dampLab); dampRow.add(dampSlider); dampRow.add(dampVal);
        sliders.add(dampRow);

        body.add(sliders, BorderLayout.CENTER);

        /* 底部：开关 + 关闭 */
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 4));
        bottom.setOpaque(false);
        final RoundedButton revToggle = new RoundedButton(revOn ? "混响 开" : "混响 关", C_PANEL2);
        revToggle.setMargin(new Insets(3, 14, 3, 14));
        revToggle.setPreferredSize(new Dimension(110, 30));
        revToggle.setOn(revOn);
        revToggle.addActionListener(e -> {
            revOn = !revOn;
            revToggle.setText(revOn ? "混响 开" : "混响 关");
            revToggle.setOn(revOn);
            applyReverbParams();
            saveState();
            statusLabel.setText(revOn ? "专业混响已开启" : "专业混响已关闭");
        });
        RoundedButton closeBtn = new RoundedButton("关闭", C_ACCENT);
        closeBtn.setMargin(new Insets(3, 14, 3, 14));
        closeBtn.setPreferredSize(new Dimension(90, 30));
        closeBtn.addActionListener(e -> dlg.dispose());
        bottom.add(revToggle);
        bottom.add(closeBtn);
        body.add(bottom, BorderLayout.SOUTH);

        dlg.add(body, BorderLayout.CENTER);
        dlg.pack();
        dlg.setLocationRelativeTo(frame);
        dlg.setVisible(true);
    }

    /* ---------- 播放列表搜索过滤 ---------- */
    /** 全角字母/数字/空格 → 半角（中文输入法下容易敲出全角字符，不转换会匹配不上） */
    private static String normalizeSearch(String s) {
        if (s == null || s.isEmpty()) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\uFF41' && c <= '\uFF5A') c = (char) (c - '\uFF41' + 'a');       /* 全角小写 */
            else if (c >= '\uFF21' && c <= '\uFF3A') c = (char) (c - '\uFF21' + 'A');   /* 全角大写 */
            else if (c >= '\uFF10' && c <= '\uFF19') c = (char) (c - '\uFF10' + '0');   /* 全角数字 */
            else if (c == '\u3000') c = ' ';                                             /* 全角空格 */
            sb.append(c);
        }
        return sb.toString();
    }

    private void applyFilter() {
        if (searchField == null || songTableModel == null) return;
        List<Song> base = (viewBase != null && !viewBase.isEmpty()) ? viewBase : songs;
        String q = normalizeSearch(searchField.getText()).trim().toLowerCase();
        if (q.isEmpty()) {
            /* 清空搜索：恢复当前视图的完整列表（D6：按 BPM 分组过滤） */
            DefaultListModel<Song> m = new DefaultListModel<>();
            for (Song s : base) if (matchBpmFilter(s)) m.addElement(s);
            songTableModel.setSource(m);
            return;
        }
        DefaultListModel<Song> fm = new DefaultListModel<>();
        for (Song s : base) {
            if (!matchBpmFilter(s)) continue;
            /* 原文匹配（中/英文直接包含）+ 文件名匹配（英文歌名/文件名里的字母）+ 拼音首字母任意位置匹配
             * 4.0.1：首字母 startsWith → contains（输入中间字母也能搜到）；文件名也参与（"jasmine"→"Jasmine.flac"） */
            String t = s.title.toLowerCase();
            String a = s.artist.toLowerCase();
            String fn = s.path.toLowerCase();
            int slash = Math.max(fn.lastIndexOf('\\'), fn.lastIndexOf('/'));
            if (slash >= 0) fn = fn.substring(slash + 1);
            int dot = fn.lastIndexOf('.');
            if (dot > 0) fn = fn.substring(0, dot);
            if (t.contains(q) || a.contains(q) || fn.contains(q)
                    || s.pinyinTitle().contains(q) || s.pinyinArtist().contains(q)) {
                fm.addElement(s);
            }
        }
        songTableModel.setSource(fm);
        if (fm.isEmpty()) {
            statusLabel.setText("当前列表中未找到匹配：试试歌名、歌手或拼音首字母");
            setStatus("当前列表中未找到匹配：试试歌名、歌手或拼音首字母", 1);
        } else {
            statusLabel.setText("在当前列表中找到 " + fm.size() + " 首");
        }
    }

    /* ==================== X4 批量操作（v3.4）：勾选 / 标签 / 分组 / 删除 / AI 分离 ==================== */

    /** 批量工具栏行（常驻；勾选 ≥1 首时批量按钮可用） */
    private void buildBatchToolbar() {
        batchToolbarRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        batchToolbarRow.setBackground(C_PANEL);
        batchSelLabel = new JLabel("已勾选 0 首");
        batchSelLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        batchSelLabel.setForeground(C_SUB);
        batchToolbarRow.add(batchSelLabel);
        batchToolbarRow.add(new JLabel("　"));
        JButton selAllBtn = mkBatchBtn("全选", "点击全选当前列表全部歌曲；已全选时再点一次取消全选");
        selAllBtn.addActionListener(e -> {
            /* 全选/取消切换：当前已全选（可见行全部在勾选集合）→ 清空；否则全选 */
            boolean all = true;
            int cnt = songTableModel.getRowCount();
            for (int r = 0; r < cnt; r++) {
                Song ss = songTableModel.songAt(r);
                if (ss != null && !checkedPaths.contains(ss.path)) { all = false; break; }
            }
            if (all && cnt > 0) checkedPaths.clear();
            else {
                for (int r = 0; r < cnt; r++) {
                    Song ss = songTableModel.songAt(r);
                    if (ss != null) checkedPaths.add(ss.path);
                }
            }
            songTableModel.fireTableDataChanged();
            updateBatchButtons();
        });
        JButton clearBtn = mkBatchBtn("清空", "取消全部勾选");
        clearBtn.addActionListener(e -> {
            checkedPaths.clear();
            songTableModel.fireTableDataChanged();
            updateBatchButtons();
        });
        batchToolbarRow.add(selAllBtn);
        batchToolbarRow.add(clearBtn);
        batchToolbarRow.add(new JLabel("　"));
        batchDelBtn = mkBatchBtn("批量删除", "从歌库移除勾选的歌曲（需确认，防止误删）");
        batchDelBtn.addActionListener(e -> batchDelete());
        batchSplitBtn = mkBatchBtn("批量 AI 分离", "对勾选歌曲批量提交 AI 人声分离（已缓存歌曲自动跳过，后台排队执行）");
        batchSplitBtn.addActionListener(e -> batchStartSplit(0));
        batchInstBtn = mkBatchBtn("批量不插电", "对勾选歌曲批量提交人声+乐器分离（伴奏版缓存，已缓存自动跳过，后台排队执行）");
        batchInstBtn.addActionListener(e -> batchStartSplit(1));
        batchToolbarRow.add(batchDelBtn);
        batchToolbarRow.add(batchSplitBtn);
        batchToolbarRow.add(batchInstBtn);
        batchToolbarRow.add(new JLabel("　"));
        /* 一键字母排序：中文按拼音，英文按 ASCII；点一下升序，再点同按钮切降序 */
        sortTitleBtn = mkBatchBtn("歌名 A→Z", "按歌名拼音字母排序（中文按拼音首字母）；再点一次切 Z→A");
        sortArtistBtn = mkBatchBtn("歌手 A→Z", "按歌手拼音字母排序；再点一次切 Z→A");
        sortTitleBtn.setPreferredSize(new Dimension(92, 26));
        sortArtistBtn.setPreferredSize(new Dimension(92, 26));
        sortTitleBtn.addActionListener(e -> {
            if (songSortCol == 1) songSortAsc = !songSortAsc;
            else { songSortCol = 1; songSortAsc = true; }
            applySortLabels();
        });
        sortArtistBtn.addActionListener(e -> {
            if (songSortCol == 2) songSortAsc = !songSortAsc;
            else { songSortCol = 2; songSortAsc = true; }
            applySortLabels();
        });
        batchToolbarRow.add(sortTitleBtn);
        batchToolbarRow.add(sortArtistBtn);
        batchToolbarRow.setVisible(true);   /* 常驻显示，批量入口靠工具栏，不靠表头符号 */
        updateBatchButtons();
        applyAiEnabled();   /* 4.0 AI 小5：批量 AI 按钮初始状态跟随总开关 */
    }

    /** 应用一键字母排序：驱动 TableRowSorter，并刷新两个按钮上的箭头标记 */
    private void applySortLabels() {
        if (sortTitleBtn != null)
            sortTitleBtn.setText(songSortCol == 1 ? (songSortAsc ? "歌名 ↑" : "歌名 ↓") : "歌名 A→Z");
        if (sortArtistBtn != null)
            sortArtistBtn.setText(songSortCol == 2 ? (songSortAsc ? "歌手 ↑" : "歌手 ↓") : "歌手 A→Z");
        if (songSorter == null) return;
        if (songSortCol == 0) {
            songSorter.setSortKeys(java.util.Collections.<javax.swing.RowSorter.SortKey>emptyList());
            return;
        }
        javax.swing.RowSorter.SortKey k = new javax.swing.RowSorter.SortKey(songSortCol,
                songSortAsc ? javax.swing.SortOrder.ASCENDING : javax.swing.SortOrder.DESCENDING);
        songSorter.setSortKeys(java.util.Collections.singletonList(k));
    }

    private JButton mkBatchBtn(String text, String tip) {
        JButton b = new RoundedButton(text, C_PANEL2);
        b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        b.setPreferredSize(new Dimension(86, 26));
        b.setToolTipText(tip);
        return b;
    }

    /** 深色模式下拉框统一深色化：Windows LAF 下 ComboBox 显示区是系统白底，setBackground/renderer 均无效，强制 Metal UI 绘制 */
    /** V4.0：通用圆角边框——paintBorder 内自绘圆角填充（用组件背景色）+ 描边，配合 setOpaque(false) 使用 */
    private static class RoundedBgBorder extends javax.swing.border.AbstractBorder {
        final int arc;
        final Color stroke;
        RoundedBgBorder(int arc, Color stroke) { this.arc = arc; this.stroke = stroke; }
        @Override public void paintBorder(Component c, Graphics g, int x, int y, int w, int h) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(c.getBackground());
            g2.fillRoundRect(x, y, w - 1, h - 1, arc, arc);
            g2.setColor(stroke);
            g2.drawRoundRect(x, y, w - 1, h - 1, arc, arc);
            g2.dispose();
        }
        @Override public java.awt.Insets getBorderInsets(Component c) { return new java.awt.Insets(3, 10, 3, 10); }
        @Override public boolean isBorderOpaque() { return false; }
    }

    /** V4.0.1：圆角滑动条 UI —— 圆角轨道（聆境绿渐变填充）+ 圆形滑块，深浅主题自适应（竖滑杆） */
    private static class RoundSliderUI extends javax.swing.plaf.basic.BasicSliderUI {
        private boolean centered = false;   /* 中置平衡模式：中点=中性档，向左偏伴奏、向右偏人声；默认 false=普通单端从左填充，其他音量/混响滑块不受影响 */
        RoundSliderUI(JSlider b) { super(b); }
        @Override public Dimension getThumbSize() { return new Dimension(16, 16); }
        @Override public void paintTrack(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int range = slider.getMaximum() - slider.getMinimum();
            int v = slider.getValue() - slider.getMinimum();
            if (slider.getOrientation() == SwingConstants.VERTICAL) {
                int x = trackRect.x + (trackRect.width - 8) / 2, w = 8;
                g2.setColor(Theme.col(0xD5DAE0, 0x303846));
                g2.fillRoundRect(x, trackRect.y, w, trackRect.height, 5, 5);
                int fh = range <= 0 ? 0 : (int) (trackRect.height * v / (double) range);
                if (fh > 0) {
                    int fy = trackRect.y + trackRect.height - fh;
                    g2.setPaint(new LinearGradientPaint(0, fy, 0, trackRect.y + trackRect.height,
                            new float[]{0f, 1f}, new Color[]{new Color(0x31, 0xC2, 0x7C), new Color(0x1F, 0xA6, 0x6B)}));
                    g2.fillRoundRect(x, fy, w, fh, 5, 5);
                }
            } else {
                /* V4.0.1：水平轨道（EQ 等水平滑块统一绿色主题） */
                int y = trackRect.y + (trackRect.height - 8) / 2, h = 8;
                g2.setColor(Theme.col(0xD5DAE0, 0x303846));
                g2.fillRoundRect(trackRect.x, y, trackRect.width, h, 5, 5);
                g2.setPaint(new LinearGradientPaint(trackRect.x, 0, trackRect.x + trackRect.width, 0,
                        new float[]{0f, 1f}, new Color[]{new Color(0x1F, 0xA6, 0x6B), new Color(0x31, 0xC2, 0x7C)}));
                if (centered) {
                    /* 中置平衡：中点=平衡原声，居中不填色；偏伴奏向左填、偏人声向右填，从中间起算 */
                    int mid = range / 2;
                    int midX = trackRect.x + trackRect.width / 2;
                    if (v < mid) {
                        int lw = range <= 0 ? 0 : (int) (trackRect.width * (mid - v) / (double) range);
                        if (lw > 0) g2.fillRoundRect(midX - lw, y, lw, h, 5, 5);
                    } else if (v > mid) {
                        int rw = range <= 0 ? 0 : (int) (trackRect.width * (v - mid) / (double) range);
                        if (rw > 0) g2.fillRoundRect(midX, y, rw, h, 5, 5);
                    }
                } else {
                    int fw = range <= 0 ? 0 : (int) (trackRect.width * v / (double) range);
                    if (fw > 0) g2.fillRoundRect(trackRect.x, y, fw, h, 5, 5);
                }
            }
            g2.dispose();
        }
        @Override public void paintThumb(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int cx = thumbRect.x + thumbRect.width / 2;
            int cy = thumbRect.y + thumbRect.height / 2;
            int d = 14;
            g2.setColor(new Color(0x31, 0xC2, 0x7C));
            g2.fillOval(cx - d / 2, cy - d / 2, d, d);
            g2.setColor(Color.WHITE);
            g2.setStroke(new BasicStroke(2f));
            g2.drawOval(cx - d / 2, cy - d / 2, d, d);
            g2.dispose();
        }
    }

    private static void styleCombo(JComboBox<?> cb) {
        cb.setBackground(Theme.C_PANEL2);
        cb.setForeground(Theme.C_TEXT);
        cb.setOpaque(false);
        cb.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 0));
        /* V4.0：圆角下拉 UI —— 圆角深色底 + 左对齐白字 + 低调细三角箭头（替换 XPStyle/Metal 直角+实心箭头） */
        cb.setUI(new javax.swing.plaf.basic.BasicComboBoxUI() {
            private final int arc = 10;
            @Override protected JButton createArrowButton() {
                JButton b = new JButton() {
                    @Override public void paint(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        g2.setColor(Theme.col(0x9AA2AC, 0x7E8B99));
                        int w = getWidth(), h = getHeight();
                        g2.fillPolygon(new int[]{w / 2 - 4, w / 2 + 4, w / 2}, new int[]{h / 2 - 1, h / 2 - 1, h / 2 + 3}, 3);
                        g2.dispose();
                    }
                };
                b.setOpaque(false); b.setContentAreaFilled(false); b.setBorder(null); b.setFocusPainted(false);
                b.setCursor(Cursor.getDefaultCursor());
                return b;
            }
            @Override public void paint(Graphics g, JComponent c) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = c.getWidth(), h = c.getHeight();
                g2.setColor(c.getBackground());
                g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc);
                g2.setColor(Theme.col(0xD8DEE4, 0x3A434D));
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);
                g2.dispose();
                super.paint(g, c);
            }
            @Override public void paintCurrentValue(Graphics g, java.awt.Rectangle bounds, boolean hasFocus) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(comboBox.getForeground());
                Object val = comboBox.getSelectedItem();
                String txt = val == null ? "" : val.toString();
                FontMetrics fm = g2.getFontMetrics();
                int y = bounds.y + (bounds.height - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(txt, bounds.x + 10, y);
                g2.dispose();
            }
        });
        cb.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object v, int idx, boolean isSel, boolean hasFocus) {
                super.getListCellRendererComponent(list, v, idx, isSel, hasFocus);
                if (Theme.isDark()) {   /* 深色：深底白字，弹窗列表同色可读 */
                    setBackground(isSel ? new Color(0x2A3A32) : new Color(0x1C1C20));
                    setForeground(isSel ? new Color(0x35D08E) : new Color(0xF0F0F0));
                } else {
                    setBackground(isSel ? new Color(0xE6F7EF) : Color.WHITE);
                    setForeground(isSel ? new Color(0x1FA66B) : new Color(0x1F2328));
                }
                setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
                return this;
            }
        });
        if (cb.isEditable()) {
            cb.getEditor().getEditorComponent().setBackground(Theme.C_PANEL2);
            cb.getEditor().getEditorComponent().setForeground(Theme.C_TEXT);
        }
    }

    /** 勾选数变化 → 刷新批量按钮可用状态（工具栏常驻） */
    private void updateBatchButtons() {
        if (batchToolbarRow == null) return;
        int n = checkedPaths.size();
        batchSelLabel.setText("已勾选 " + n + " 首");
        boolean on = n > 0;
        /* v3.5：批量工具栏仅本地音乐视图显示 */
        batchToolbarRow.setVisible(viewState == 0);
        batchDelBtn.setEnabled(on);
        batchSplitBtn.setEnabled(on);
        batchInstBtn.setEnabled(on);
    }

    private java.util.List<Song> checkedSongs() {
        java.util.List<Song> out = new ArrayList<>();
        for (Song s : songs) if (checkedPaths.contains(s.path)) out.add(s);
        return out;
    }

    /** 批量删除：确认弹窗 → 移除歌库条目（同右键移除，只移列表不删磁盘） */
    private void batchDelete() {
        java.util.List<Song> sel = checkedSongs();
        if (sel.isEmpty()) return;
        int r = JOptionPane.showConfirmDialog(frame,
                "确定要从歌库移除这 " + sel.size() + " 首歌吗？\n（仅从播放列表移除，不删除磁盘上的音频文件；勾选状态将清空）",
                "批量删除确认", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (r != JOptionPane.YES_OPTION) {
            statusLabel.setText("已取消批量删除");
            return;
        }
        for (Song s : sel) {
            int ci = songs.indexOf(s);
            songs.remove(s);
            listModel.removeElement(s);
            if (ci >= 0) {
                if (ci == currentIndex) currentIndex = -1;
                else if (ci < currentIndex) currentIndex--;
            }
            checkedPaths.remove(s.path);
        }
        applyFilter();
        updateBatchButtons();
        statusLabel.setText("已从歌库移除 " + sel.size() + " 首歌");
    }

    /** 批量分离：已缓存跳过，其余进队列后台排队执行（kind 0=人声版 1=不插电伴奏版 2=纯伴奏KTV 3=混音台6轨） */
    private void batchStartSplit() { batchStartSplit(0); }
    private void batchStartSplit(int kind) {
        java.util.List<Song> sel = checkedSongs();
        if (sel.isEmpty()) return;
        if (!AI_ENABLED) { statusLabel.setText("AI 总开关已关闭（设置→AI 总开关），请先开启"); return; }
        if (batchSplitting) { statusLabel.setText("批量分离进行中，请等当前批次完成"); return; }
        batchSplitKind = kind;
        int added = 0, cached = 0;
        batchSplitQueue.clear();
        batchSplitOk = batchSplitFail = 0;
        batchSplitTotal = sel.size();
        for (Song s : sel) {
            boolean hit;
            if (kind == 1) hit = instCacheFile(s).exists();
            else if (kind == 2) hit = karaCacheFile(s).exists();
            else if (kind == 3) hit = mixStemsReady(s);
            else hit = vocalCacheFile(s).exists();
            if (hit) { cached++; continue; }
            batchSplitQueue.add(s);
            added++;
        }
        if (added == 0) {
            statusLabel.setText("勾选的 " + sel.size() + " 首均已分离过（缓存命中），无需重复");
            return;
        }
        statusLabel.setText("批量分离已提交：" + added + " 首排队" + (cached > 0 ? "，" + cached + " 首已缓存跳过" : ""));
        opLog("批量 AI 分离已提交：" + added + " 首排队" + (cached > 0 ? "（" + cached + " 首缓存跳过）" : "") + "，类型 kind=" + kind);
        refreshAiTaskPanel();
        pumpBatchSplit();
    }

    private void pumpBatchSplit() {
        if (batchSplitting || batchSplitQueue.isEmpty()) return;
        Song next = batchSplitQueue.poll();
        if (next == null) return;
        batchSplitting = true;
        runBatchSplitWorker(next);
    }

    /** 单首批量分离 worker：独立于播放模式的 vocalMode，只写缓存文件 + 进度反馈（4.0 AI 小1/小2：支持取消 + 进度面板联动） */
    private void runBatchSplitWorker(final Song s) {
        final String disp = s.displayShort();
        batchCurrentDisp = disp;
        setStatus("正在批量分离（" + disp + "）… 剩余 " + batchSplitQueue.size() + " 首", 0);
        batchCancelFlag = false;
        SwingWorker<String, Void> w = new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                try {
                    File out;
                    java.util.List<String> cmd = new java.util.ArrayList<>();
                    cmd.add(PYTHON); cmd.add(VOCAL_SPLITTER);
                    cmd.add("--in"); cmd.add(s.path);
                    if (batchSplitKind == 3) {
                        out = new File(mixBase(s));
                        new File(MIX_DIR).mkdirs();
                        cmd.add("--out"); cmd.add(out.getAbsolutePath());
                        cmd.add("--mode"); cmd.add("stems");
                        cmd.add("--model"); cmd.add("htdemucs_6s");
                    } else {
                        out = (batchSplitKind == 1) ? instCacheFile(s)
                                : (batchSplitKind == 2) ? karaCacheFile(s) : vocalCacheFile(s);
                        File outDir = out.getParentFile();
                        if (outDir != null && !outDir.exists()) outDir.mkdirs();
                        cmd.add("--out"); cmd.add(out.getAbsolutePath());
                        if (batchSplitKind == 2) { cmd.add("--mode"); cmd.add("instrumental"); }
                    }
                    cmd.add("--ffmpeg"); cmd.add(FFMPEG);
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(true);
                    final Process p = pb.start();
                    batchProc = p;
                    byte[] buf = new byte[4096];
                    try (java.io.InputStream is = p.getInputStream()) {
                        while (is.read(buf) >= 0) {
                            if (batchCancelFlag) { p.destroy(); return "cancelled"; }   /* 4.0 AI 小1：取消当前任务 */
                        }
                    }
                    int code = p.waitFor();
                    if (batchCancelFlag) return "cancelled";
                    boolean ok = (code == 0)
                            && (batchSplitKind == 3 ? mixStemsReady(s)
                                : (out.exists() && out.length() > 0));
                    return ok ? "ok" : "fail";
                } catch (Exception ex) {
                    return batchCancelFlag ? "cancelled" : "fail";
                } finally {
                    batchProc = null;
                }
            }
            @Override
            protected void done() {
                batchSplitting = false;
                batchProc = null;
                String r = null;
                try { r = get(); } catch (Exception ignored) {}
                if ("cancelled".equals(r)) {
                    batchCancelFlag = false;
                    batchCurrentDisp = null;
                    setStatus("已取消当前 AI 任务（剩余 " + batchSplitQueue.size() + " 首排队）", 1);
                    refreshAiTaskPanel();
                    return;
                }
                if ("ok".equals(r)) batchSplitOk++; else if ("fail".equals(r)) batchSplitFail++;
                if (batchSplitQueue.isEmpty()) {
                    batchCurrentDisp = null;
                    opLog("批量 AI 分离完成：成功 " + batchSplitOk + " 首" + (batchSplitFail > 0 ? "，失败 " + batchSplitFail + " 首" : "") + "（共 " + batchSplitTotal + " 首）");
                    setStatus("批量分离完成：成功 " + batchSplitOk + " 首" + (batchSplitFail > 0 ? "，失败 " + batchSplitFail + " 首" : "") + "（共 " + batchSplitTotal + " 首）",
                            batchSplitFail > 0 ? 1 : 0);
                } else {
                    pumpBatchSplit();
                }
                refreshAiTaskPanel();
            }
        };
        w.execute();
    }

    /* X4 标签/分组体系已整体移除（4.2：主界面最后一列改为自动码率，不再需要打标） */


    /* ---------- 左侧导航视图切换：本地音乐 / 最近播放 ---------- */
    private void showLocalView() {
        viewState = 0;
        if (splitFilterRow != null) splitFilterRow.setVisible(false);
        if (smartFilterRow != null) smartFilterRow.setVisible(false);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(true);   /* v3.5：批量工具栏仅本地音乐页显示 */
        showTableCards();
        viewBase = songs;
        setNavHighlight(0);
        if (searchField != null) searchField.setText("");
        applyFilter();   /* 显式恢复全列表：setText 相同内容不触发 DocumentListener，必须主动刷新 */
        if (tableTitleRef != null) tableTitleRef.setText("本地音乐 · " + songs.size() + " 首");
    }

    /** v3.6：切回歌曲表格卡片（头部+主体） */
    private void showTableCards() {
        if (headCards != null) ((CardLayout) headCards.getLayout()).show(headCards, "headTable");
        if (bodyCards != null) ((CardLayout) bodyCards.getLayout()).show(bodyCards, "bodyTable");
    }

    private void showRecentView() {
        viewState = 1;
        if (splitFilterRow != null) splitFilterRow.setVisible(false);
        if (smartFilterRow != null) smartFilterRow.setVisible(false);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(false);   /* 仅本地音乐页显示 */
        showTableCards();
        /* 先用本地记录（毫秒级）立即渲染，免得 UI 线程同步查 MySQL 卡顿；
         * 再后台补 MySQL 记录，完成后回到 EDT 刷新列表。 */
        rebuildRecent(MusicPlayerDB.recentPaths(50, false));
        Thread t = new Thread(() -> {
            List<String> full = MusicPlayerDB.recentPaths(50, true);
            try {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    /* 竞态防护：用户已切走就丢弃迟到的刷新，否则会把刚切到的本地列表又覆盖回最近播放 */
                    if (viewState == 1) rebuildRecent(full);
                });
            } catch (Throwable ignored) {}
        }, "recent-db");
        t.setDaemon(true);
        t.start();
        setNavHighlight(1);
    }

    /** 2.1 功能④：我的收藏视图（右键歌曲「收藏」后这里一键只看收藏） */
    private void showFavView() {
        viewState = 4;
        if (splitFilterRow != null) splitFilterRow.setVisible(false);
        if (smartFilterRow != null) smartFilterRow.setVisible(false);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(false);   /* 仅本地音乐页显示 */
        showTableCards();
        List<Song> favs = new ArrayList<>();
        for (String p : favPaths) {
            for (Song s : songs) {
                if (s.path.equals(p)) { favs.add(s); break; }
            }
        }
        viewBase = favs;
        setNavHighlight(4);
        if (searchField != null) searchField.setText("");
        DefaultListModel<Song> m = new DefaultListModel<>();
        for (Song s : favs) m.addElement(s);
        songTableModel.setSource(m);
        if (tableTitleRef != null) tableTitleRef.setText("我的收藏 · " + favs.size() + " 首");
        if (favs.isEmpty()) statusLabel.setText("还没有收藏：右键歌曲选「收藏」，就出现在这里");
    }

    /* ---------- 收藏读写（favorites.json，Gson） ---------- */
    private void loadFavorites() {
        favPaths.clear();
        try (java.io.Reader r = new java.io.InputStreamReader(new java.io.FileInputStream(FAVORITES), java.nio.charset.StandardCharsets.UTF_8)) {
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
            if (root.has("favs")) {
                com.google.gson.JsonArray arr = root.getAsJsonArray("favs");
                for (com.google.gson.JsonElement el : arr) favPaths.add(el.getAsString());
            }
        } catch (Exception ignored) {}
    }

    private void saveFavorites() {
        try {
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (String p : favPaths) arr.add(p);
            root.add("favs", arr);
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(FAVORITES), java.nio.charset.StandardCharsets.UTF_8)) {
                w.write(root.toString());
            }
        } catch (Exception ignored) {}
    }

    private boolean isFavorite(Song s) { return favPaths.contains(s.path); }

    private void toggleFavorite(Song s) {
        if (!favPaths.remove(s.path)) favPaths.add(s.path);
        saveFavorites();
        if (viewState == 4) showFavView();   /* 收藏视图里取消收藏：立即刷新列表 */
    }

    /** 按路径列表重建「最近播放」表格（在 EDT 调用） */
    private void rebuildRecent(List<String> paths) {
        if (viewState != 1) return;   /* 双保险：已切走时迟到的回调不许碰表格 */
        List<Song> recents = new ArrayList<>();
        for (String p : paths) {
            for (Song s : songs) {
                if (s.path.equals(p)) { recents.add(s); break; }
            }
        }
        viewBase = recents;
        if (songTableModel != null) {
            DefaultListModel<Song> rm = new DefaultListModel<>();
            for (Song s : recents) rm.addElement(s);
            songTableModel.setSource(rm);
        }
        if (tableTitleRef != null) {
            tableTitleRef.setText(recents.isEmpty()
                    ? "最近播放（暂无记录，先播放几首吧）"
                    : "最近播放 · " + recents.size() + " 首");
        }
    }

    /** 「已分离」视图：列出已分离缓存的歌，可按 人声/不插电/混音台/全部分离 细分 */
    private void showSplitView() {
        viewState = 2;
        if (smartFilterRow != null) smartFilterRow.setVisible(false);
        if (splitFilterRow != null) splitFilterRow.setVisible(true);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(false);   /* 仅本地音乐页显示 */
        showTableCards();
        refreshSplitFilterBtns();
        List<Song> split = new ArrayList<>();
        for (Song s : songs) {
            if (splitMatch(s, splitFilter)) split.add(s);
        }
        viewBase = split;
        if (songTableModel != null) {
            DefaultListModel<Song> rm = new DefaultListModel<>();
            for (Song s : split) rm.addElement(s);
            songTableModel.setSource(rm);
        }
        if (tableTitleRef != null) {
            String name = SPLIT_FILTER_NAMES[splitFilter];
            tableTitleRef.setText(split.isEmpty()
                    ? name + " · 还没有，先点「AI人声/乐器模式/混音台」分离一首"
                    : name + " · " + split.size() + " 首");
        }
        setNavHighlight(2);
    }

    /** 已分离细分匹配：0=全部(任一) 1=人声 2=不插电 3=混音台 4=全部分离(三种都有) */
    private boolean splitMatch(Song s, int f) {
        switch (f) {
            case 1: return vocalCacheFile(s).exists();
            case 2: return instCacheFile(s).exists();
            case 3: return mixStemsReady(s);
            case 4: return vocalCacheFile(s).exists() && instCacheFile(s).exists() && mixStemsReady(s);
            default:
                return vocalCacheFile(s).exists() || instCacheFile(s).exists()
                        || karaCacheFile(s).exists() || mixStemsReady(s);
        }
    }
    private void refreshSplitFilterBtns() {
        if (splitFilterBtns == null) return;
        for (int i = 0; i < splitFilterBtns.length; i++) {
            if (splitFilterBtns[i] != null) splitFilterBtns[i].setOn(i == splitFilter);
        }
    }

    /** 「AI换声」视图：列出 AI 换声完成的歌（artist 标记为「周杰伦（AI）」） */
    private void showAiView() {
        viewState = 3;
        if (splitFilterRow != null) splitFilterRow.setVisible(false);
        if (smartFilterRow != null) smartFilterRow.setVisible(false);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(false);   /* 仅本地音乐页显示 */
        showTableCards();
        List<Song> ais = new ArrayList<>();
        for (Song s : songs) {
            if ("周杰伦（2004 AI）".equals(s.artist)) ais.add(s);
        }
        viewBase = ais;
        if (songTableModel != null) {
            DefaultListModel<Song> rm = new DefaultListModel<>();
            for (Song s : ais) rm.addElement(s);
            songTableModel.setSource(rm);
        }
        if (tableTitleRef != null) {
            tableTitleRef.setText(ais.isEmpty()
                    ? "AI 换声 · 还没有，右键歌曲点「AI 换声（周杰伦 2004）」生成一首"
                    : "AI 换声 · " + ais.size() + " 首");
        }
        setNavHighlight(3);
    }

    /* ==================== 4.3 智能歌单（按 BPM / 响度自动分类） ==================== */
    private void showSmartView() {
        viewState = 6;
        if (splitFilterRow != null) splitFilterRow.setVisible(false);
        if (smartFilterRow != null) smartFilterRow.setVisible(true);
        if (batchToolbarRow != null) batchToolbarRow.setVisible(false);
        showTableCards();
        refreshSmartFilterBtns();
        if (searchField != null) searchField.setText("");
        List<Song> list = new ArrayList<>();
        for (Song s : songs) if (smartMatch(s, smartFilter)) list.add(s);
        final int f = smartFilter;
        list.sort((a, b) -> {
            Double ba = bpmCache.get(a.path), bb = bpmCache.get(b.path);
            Double la = loudCache.get(a.path), lb = loudCache.get(b.path);
            double va = ba != null ? ba : (la != null ? la : 0);
            double vb = bb != null ? bb : (lb != null ? lb : 0);
            switch (f) {
                case 0: return Double.compare(bb != null ? bb : -1, ba != null ? ba : -1);   /* 跑步：BPM 从快到慢 */
                case 1: return Double.compare(va, vb);                                        /* 安静：由慢到快 */
                case 2: return Double.compare(lb != null ? lb : -99, la != null ? la : -99);  /* 高能：响度从高到低 */
                default: return Double.compare(la != null ? la : 99, lb != null ? lb : 99);    /* 深夜：响度从低到高 */
            }
        });
        viewBase = list;
        DefaultListModel<Song> m = new DefaultListModel<>();
        for (Song s : list) m.addElement(s);
        songTableModel.setSource(m);
        if (tableTitleRef != null) {
            tableTitleRef.setText(SMART_FILTER_NAMES[f] + " · " + list.size() + " 首"
                    + (list.isEmpty() ? "（先点右上角搜索框旁的在线分析/播放几首，BPM 和响度会自动入库）" : ""));
        }
        statusLabel.setText(SMART_FILTER_DESC[f]);
        setNavHighlight(6);
    }

    /** 规则判断：0 跑步燃曲 1 安静放松 2 高能热歌 3 深夜耳语 */
    private boolean smartMatch(Song s, int f) {
        Double b = bpmCache.get(s.path);
        Double l = loudCache.get(s.path);
        switch (f) {
            case 0: return b != null && b >= 120 && b <= 190;
            case 1: return (b != null && b > 0 && b < 100) || (b == null && l != null && l <= -15);
            case 2: return (l != null && l >= -12) || (b != null && b >= 150);
            default: return (l != null && l <= -16) || (b != null && b > 0 && b <= 85);
        }
    }

    private void refreshSmartFilterBtns() {
        if (smartFilterBtns == null) return;
        for (int i = 0; i < smartFilterBtns.length; i++) {
            if (smartFilterBtns[i] != null) smartFilterBtns[i].setOn(i == smartFilter);
        }
    }

    /* ==================== X3 听歌报告（v3.6，独立窗口·与主程序共享统计后台） ==================== */

    private void showReportView() {
        if (!reportInited) { buildReportCards(); reportInited = true; }
        ((CardLayout) headCards.getLayout()).show(headCards, "headReport");
        ((CardLayout) bodyCards.getLayout()).show(bodyCards, "bodyReport");
        setNavHighlight(5);
        loadReportAsync();
    }

    /** 4.0.1：听歌报告内置主界面卡片（headReport/bodyReport），不再弹独立窗口 */
    private void buildReportCards() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(C_PANEL);

        /* 顶部：标题 + 状态 + 刷新/导出 */
        JPanel top = new JPanel(new BorderLayout(12, 0));
        top.setBackground(C_PANEL);
        top.setBorder(BorderFactory.createEmptyBorder(12, 16, 8, 16));
        JPanel topLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 2));
        topLeft.setOpaque(false);
        JLabel title = new JLabel("听歌报告");
        title.setFont(new Font("Microsoft YaHei", Font.BOLD, 17));
        title.setForeground(C_TEXT);
        topLeft.add(title);
        reportRefreshing = new JLabel(" ");
        reportRefreshing.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        reportRefreshing.setForeground(C_SUB);
        topLeft.add(reportRefreshing);
        top.add(topLeft, BorderLayout.WEST);

        JPanel topBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        topBtns.setOpaque(false);
        JButton refreshBtn = darkButton("刷新统计");
        refreshBtn.addActionListener(e -> loadReportAsync());
        topBtns.add(refreshBtn);
        JButton exportBtn = darkButton("导出 HTML 报告");
        exportBtn.setToolTipText("一键导出听歌报告为 HTML，浏览器可直接打开（答辩演示用）");
        exportBtn.addActionListener(e -> exportReportHtml());
        topBtns.add(exportBtn);
        top.add(topBtns, BorderLayout.EAST);
        root.add(top, BorderLayout.NORTH);

        /* 中部内容（滚动） */
        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setBackground(C_PANEL);

        /* 统计卡 */
        JPanel cardRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 10));
        cardRow.setOpaque(false);
        statPlays = reportCard(cardRow, "总播放次数");
        statTime  = reportCard(cardRow, "累计播放时长");
        statSongs = reportCard(cardRow, "播放歌曲数");
        content.add(cardRow);

        JLabel emptyHint = new JLabel("还没有播放记录，先去听几首歌吧～播放后点「刷新统计」查看报告");
        emptyHint.setForeground(C_SUB);
        emptyHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        emptyHint.setVisible(false);
        content.add(emptyHint);
        reportEmptyHint = emptyHint;

        content.add(sectionLabel("歌曲播放 TOP 10"));
        reportTopTable = new JTable(new javax.swing.table.DefaultTableModel(
                new Object[]{"#", "歌曲", "歌手", "播放次数", "时长"}, 0) {
            public boolean isCellEditable(int r, int c) { return false; }
        });
        reportTopTable.setRowHeight(30);
        reportTopTable.setShowGrid(false);
        reportTopTable.setIntercellSpacing(new Dimension(0, 0));
        reportTopTable.setSelectionBackground(C_SELECT);
        reportTopTable.setSelectionForeground(C_TEXT);
        reportTopTable.getTableHeader().setBackground(C_PANEL2);
        reportTopTable.getTableHeader().setForeground(C_SUB);
        reportTopTable.getTableHeader().setReorderingAllowed(false);
        for (int i = 0; i < reportTopTable.getColumnModel().getColumnCount(); i++) {
            reportTopTable.getColumnModel().getColumn(i).setCellRenderer(new ReportRenderer());
        }
        javax.swing.table.TableColumn c0 = reportTopTable.getColumnModel().getColumn(0);
        c0.setPreferredWidth(36); c0.setMaxWidth(48);
        JScrollPane topScroll = new JScrollPane(reportTopTable);
        topScroll.setPreferredSize(new Dimension(0, 210));
        topScroll.setBackground(C_PANEL2);
        topScroll.getViewport().setBackground(C_PANEL2);
        topScroll.setBorder(BorderFactory.createLineBorder(C_BORDER));
        topScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        attachFastWheel(topScroll);
        JPanel topWrap = new JPanel(new BorderLayout());   /* 4.0.1：表格包一层容器，铺满中间区宽度 */
        topWrap.setOpaque(false);
        topWrap.add(topScroll, BorderLayout.CENTER);
        content.add(topWrap);

        content.add(sectionLabel("BPM 分布 · 常听歌手（速度区间 / 歌手 TOP 8）"));
        reportBar = new ReportBarPanel();
        reportPie = new ReportPiePanel();
        JPanel charts = new JPanel(new GridLayout(1, 2, 14, 0));   /* 4.0.1：BPM 柱状图 + 常听歌手饼图并排，各占一半宽 */
        charts.setOpaque(false);
        charts.add(reportBar);
        charts.add(reportPie);
        content.add(charts);

        content.add(Box.createVerticalStrut(18));

        JScrollPane sc = new JScrollPane(content);
        sc.setBorder(null);
        sc.setBackground(C_PANEL);
        sc.getViewport().setBackground(C_PANEL);
        attachFastWheel(sc);
        root.add(sc, BorderLayout.CENTER);
        /* 4.0.1：拆成主界面双卡片——头部（标题/状态/按钮）挂 headCards，内容（统计/图表）挂 bodyCards */
        headCards.add(top, "headReport");
        bodyCards.add(sc, "bodyReport");
    }

    private JLabel reportEmptyHint;

    private JLabel reportCard(JPanel row, String name) {
        JPanel card = new JPanel(new BorderLayout(0, 4));
        card.setBackground(C_PANEL2);
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_BORDER),
                BorderFactory.createEmptyBorder(10, 16, 10, 16)));
        card.setPreferredSize(new Dimension(180, 64));
        JLabel n = new JLabel(name);
        n.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        n.setForeground(C_SUB);
        card.add(n, BorderLayout.NORTH);
        JLabel v = new JLabel("—");
        v.setFont(new Font("Microsoft YaHei", Font.BOLD, 22));
        v.setForeground(C_TEXT);
        card.add(v, BorderLayout.CENTER);
        row.add(card);
        return v;
    }

    private JLabel sectionLabel(String text) {
        JLabel l = new JLabel(text);
        l.setFont(new Font("Microsoft YaHei", Font.BOLD, 14));
        l.setForeground(C_TEXT);
        l.setBorder(BorderFactory.createEmptyBorder(14, 4, 6, 4));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private JButton darkButton(String text) {
        JButton b = new JButton(text);
        b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
        b.setBackground(C_PANEL2);
        b.setForeground(C_TEXT);
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_BORDER),
                BorderFactory.createEmptyBorder(4, 14, 4, 14)));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    private Song findSongByPath(String path, List<Song> pool) {
        for (Song s : pool) {
            if (s.path != null && s.path.equals(path)) return s;
        }
        return null;
    }

    /** 重新读取数据库统计（后台线程，直连 MySQL，与主程序共享数据后台） */
    private void loadReportAsync() {
        if (!reportInited) return;
        reportRefreshing.setText("正在统计…");
        reportRefreshing.setForeground(C_SUB);
        final List<Song> snap = new ArrayList<>(songs);
        new SwingWorker<Object[], Void>() {
            @Override protected Object[] doInBackground() {
                MusicPlayerDB.ReportStats st = MusicPlayerDB.getStats();
                /* BPM 分布：遍历歌库 + bpmCache（内存 Map） */
                int slow = 0, mid = 0, fast = 0;
                for (Song s : snap) {
                    Double b = bpmCache.get(s.path);
                    if (b == null || b <= 0) continue;
                    if (b < 90) slow++; else if (b < 120) mid++; else fast++;
                }
                return new Object[]{ st, slow, mid, fast };
            }
            @Override protected void done() {
                try {
                    Object[] r = get();
                    lastReport = r;
                    renderReport((MusicPlayerDB.ReportStats) r[0], (Integer) r[1],
                            (Integer) r[2], (Integer) r[3]);
                } catch (Exception e) {
                    reportRefreshing.setText("统计失败，请重试");
                    reportRefreshing.setForeground(new java.awt.Color(0xF0, 0x6A, 0x6A));
                }
            }
        }.execute();
    }

    private void renderReport(MusicPlayerDB.ReportStats st, int slow, int mid, int fast) {
        if (!reportInited) return;
        boolean hasData = st.totalPlays > 0 || st.topSongs.size() > 0 || slow + mid + fast > 0;
        reportEmptyHint.setVisible(!hasData);
        statPlays.setText(String.format(java.util.Locale.ROOT, "%,d 次", st.totalPlays));
        statTime.setText(fmtTime(st.totalDurationSec));
        statSongs.setText(String.format(java.util.Locale.ROOT, "%,d 首", st.songCount));
        reportRefreshing.setText(hasData ? "已更新" : "暂无数据");
        reportRefreshing.setForeground(hasData ? new java.awt.Color(0x3C, 0xC9, 0x8A) : C_SUB);
        /* TOP 表 */
        javax.swing.table.DefaultTableModel tm = (javax.swing.table.DefaultTableModel) reportTopTable.getModel();
        tm.setRowCount(0);
        int rank = 1;
        for (Object[] row : st.topSongs) {
            tm.addRow(new Object[]{ rank++, row[0], row[1], row[3], fmtDur(((Number) row[4]).doubleValue()) });
        }
        /* 图表 */
        reportBar.setData(new int[]{ slow, mid, fast });
        reportPie.setData(st.topArtists, st.totalPlays);
    }

    private static String fmtTime(double sec) {
        if (sec <= 0) return "0 分钟";
        long s = Math.round(sec);
        long h = s / 3600, m = (s % 3600) / 60, r = s % 60;
        if (h > 0) return h + " 小时 " + m + " 分钟";
        if (m > 0) return m + " 分钟 " + r + " 秒";
        return r + " 秒";
    }

    private static String fmtDur(double sec) {
        long s = Math.round(sec);
        return String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    /** 导出 HTML 报告（自包含，内联 CSS + SVG 图表，浏览器直接打开） */
    private void exportReportHtml() {
        if (lastReport == null) {
            reportRefreshing.setText("请先刷新统计");
            reportRefreshing.setForeground(C_WARN);
            return;
        }
        JFileChooser fc = new JFileChooser(lastReportDir != null ? lastReportDir : System.getProperty("user.dir"));
        fc.setSelectedFile(new File("听歌报告.html"));
        if (fc.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (f == null) return;
        if (!f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".html")) {
            f = new File(f.getParentFile(), f.getName() + ".html");
        }
        try {
            java.nio.file.Files.write(f.toPath(), buildReportHtml(lastReport).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            lastReportDir = f.getParent();
            try { Desktop.getDesktop().open(f); } catch (Throwable ignored) {}
            reportRefreshing.setText("已导出：" + f.getName());
            reportRefreshing.setForeground(new java.awt.Color(0x3C, 0xC9, 0x8A));
        } catch (Exception ex) {
            reportRefreshing.setText("导出失败：" + ex.getMessage());
            reportRefreshing.setForeground(new java.awt.Color(0xF0, 0x6A, 0x6A));
        }
    }

    private static String htmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** SVG 扇形 path（饼图）：中心(cx,cy)，半径 r，起角 startDeg，扫角 sweepDeg（顺时针） */
    private static String svgPiePath(double cx, double cy, double r, double startDeg, double sweepDeg) {
        double a0 = Math.toRadians(startDeg - 90);
        double a1 = Math.toRadians(startDeg + sweepDeg - 90);
        double x1 = cx + r * Math.cos(a0), y1 = cy + r * Math.sin(a0);
        double x2 = cx + r * Math.cos(a1), y2 = cy + r * Math.sin(a1);
        int large = sweepDeg > 180 ? 1 : 0;
        return String.format(java.util.Locale.ROOT, "M%.1f %.1f L%.1f %.1f A%.1f %.1f 0 %d 1 %.1f %.1f Z",
                cx, cy, x1, y1, r, r, large, x2, y2);
    }

    private String buildReportHtml(Object[] r) {
        MusicPlayerDB.ReportStats st = (MusicPlayerDB.ReportStats) r[0];
        int slow = (Integer) r[1], mid = (Integer) r[2], fast = (Integer) r[3];
        StringBuilder h = new StringBuilder();
        h.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">");
        h.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>听歌报告 · 聆境 EchoRealm</title>");
        h.append("<style>");
        h.append("body{background:#10151B;color:#E8ECF1;font-family:'Microsoft YaHei',sans-serif;margin:0;padding:32px 10%}");
        h.append("h1{font-size:26px;margin:0 0 4px}h2{font-size:17px;margin:28px 0 10px;color:#8FB3E8}");
        h.append(".meta{color:#8A94A6;font-size:13px;margin-bottom:22px}");
        h.append(".cards{display:flex;gap:18px;flex-wrap:wrap}");
        h.append(".card{background:#1A2129;border:1px solid #2A3542;border-radius:10px;padding:16px 22px;min-width:150px}");
        h.append(".card .k{color:#8A94A6;font-size:13px}.card .v{font-size:26px;font-weight:bold;margin-top:6px}");
        h.append("table{width:100%;border-collapse:collapse;background:#1A2129;border:1px solid #2A3542;border-radius:10px;font-size:14px}");
        h.append("th{color:#8A94A6;text-align:left;padding:10px 14px;border-bottom:1px solid #2A3542;font-weight:normal}");
        h.append("td{padding:9px 14px;border-bottom:1px solid #222B36}");
        h.append(".rank{color:#8FB3E8;font-weight:bold;width:44px}");
        h.append("svg{background:#1A2129;border:1px solid #2A3542;border-radius:10px}");
        h.append("footer{color:#5D6778;font-size:12px;margin-top:34px;text-align:center}");
        h.append("</style></head><body>");
        h.append("<h1>听歌报告</h1>");
        String now = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date());
        h.append("<div class=\"meta\">聆境 EchoRealm 4.2 · 生成时间 ").append(now).append("</div>");

        /* 统计卡 */
        h.append("<div class=\"cards\">");
        h.append("<div class=\"card\"><div class=\"k\">总播放次数</div><div class=\"v\">").append(st.totalPlays).append("</div></div>");
        h.append("<div class=\"card\"><div class=\"k\">累计播放时长</div><div class=\"v\">").append(fmtTime(st.totalDurationSec)).append("</div></div>");
        h.append("<div class=\"card\"><div class=\"k\">播放歌曲数</div><div class=\"v\">").append(st.songCount).append("</div></div>");
        h.append("</div>");

        /* TOP 表 */
        h.append("<h2>歌曲播放 TOP 10</h2><table><tr><th>#</th><th>歌曲</th><th>歌手</th><th>播放次数</th><th>时长</th></tr>");
        int rank = 1;
        if (st.topSongs.isEmpty()) {
            h.append("<tr><td class=\"rank\">—</td><td colspan=\"4\">暂无播放记录</td></tr>");
        } else {
            for (Object[] row : st.topSongs) {
                h.append("<tr><td class=\"rank\">").append(rank++).append("</td><td>")
                 .append(htmlEscape((String) row[0])).append("</td><td>")
                 .append(htmlEscape((String) row[1])).append("</td><td>")
                 .append(row[3]).append("</td><td>")
                 .append(fmtDur(((Number) row[4]).doubleValue())).append("</td></tr>");
            }
        }
        h.append("</table>");

        /* BPM 柱状图（SVG） */
        h.append("<h2>BPM 分布 · 速度区间歌曲数</h2><svg width=\"520\" height=\"230\" viewBox=\"0 0 520 230\" xmlns=\"http://www.w3.org/2000/svg\">");
        int[] bv = { slow, mid, fast };
        String[] bl = { "慢速 <90", "中速 90-120", "快速 >120" };
        int maxB = Math.max(1, Math.max(slow, Math.max(mid, fast)));
        int baseY = 190, barMax = 140;
        for (int i = 0; i < 3; i++) {
            int bh = (int) ((double) bv[i] / maxB * barMax);
            int x = 60 + i * 150;
            h.append("<rect x=\"").append(x).append("\" y=\"").append(baseY - bh).append("\" width=\"70\" height=\"")
             .append(bh).append("\" rx=\"4\" fill=\"").append(CHART_COLORS[i]).append("\"/>");
            h.append("<text x=\"").append(x + 35).append("\" y=\"").append(baseY - bh - 8)
             .append("\" fill=\"#E8ECF1\" font-size=\"14\" text-anchor=\"middle\" font-weight=\"bold\">").append(bv[i]).append("</text>");
            h.append("<text x=\"").append(x + 35).append("\" y=\"").append(baseY + 22)
             .append("\" fill=\"#8A94A6\" font-size=\"13\" text-anchor=\"middle\">").append(bl[i]).append("</text>");
        }
        h.append("</svg>");

        /* 歌手饼图（SVG 扇形） */
        h.append("<h2>常听歌手 TOP 8</h2><svg width=\"520\" height=\"250\" viewBox=\"0 0 520 250\" xmlns=\"http://www.w3.org/2000/svg\">");
        if (st.topArtists.isEmpty()) {
            h.append("<text x=\"260\" y=\"125\" fill=\"#8A94A6\" font-size=\"14\" text-anchor=\"middle\">暂无数据</text>");
        } else {
            double total = 0;
            for (Object[] a : st.topArtists) total += ((Number) a[1]).doubleValue();
            double cx = 110, cy = 125, rad = 78, start = 0;
            int ci = 0;
            for (Object[] a : st.topArtists) {
                double cnt = ((Number) a[1]).doubleValue();
                double sweep = total > 0 ? cnt / total * 360 : 0;
                if (sweep > 0.5) {
                    h.append("<path d=\"").append(svgPiePath(cx, cy, rad, start, sweep))
                     .append("\" fill=\"").append(CHART_COLORS[ci % CHART_COLORS.length]).append("\" stroke=\"#10151B\" stroke-width=\"1\"/>");
                }
                start += sweep;
                ci++;
            }
            /* 图例 */
            int ly = 40, ci2 = 0;
            for (Object[] a : st.topArtists) {
                long cnt = ((Number) a[1]).longValue();
                double pct = total > 0 ? cnt / total * 100 : 0;
                h.append("<rect x=\"240\" y=\"").append(ly - 12).append("\" width=\"12\" height=\"12\" rx=\"3\" fill=\"")
                 .append(CHART_COLORS[ci2 % CHART_COLORS.length]).append("\"/>");
                h.append("<text x=\"260\" y=\"").append(ly).append("\" fill=\"#E8ECF1\" font-size=\"13\">")
                 .append(htmlEscape((String) a[0])).append(" · ").append(cnt).append(" 次 · ")
                 .append(String.format(java.util.Locale.ROOT, "%.1f", pct)).append("%</text>");
                ly += 24;
                ci2++;
            }
        }
        h.append("</svg>");
        h.append("<footer>由聆境 EchoRealm 4.2 生成 · 数据来源：播放记录数据库</footer>");
        h.append("</body></html>");
        return h.toString();
    }

    private static final String[] CHART_COLORS = { "#5B8FF9", "#5AD8A6", "#F6BD16", "#6DC8EC",
            "#945FB9", "#FF9845", "#269A99", "#FF99C3" };

    /** 报告表格深色渲染器 */
    class ReportRenderer extends javax.swing.table.DefaultTableCellRenderer {
        ReportRenderer() {
            setOpaque(true);
        }
        @Override public Component getTableCellRendererComponent(JTable table, Object value,
                boolean isSelected, boolean hasFocus, int row, int column) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            setBackground(isSelected ? C_SELECT : (row % 2 == 0 ? C_PANEL2 : C_PANEL));
            setForeground(isSelected ? C_TEXT : C_TEXT);
            setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));
            if (column == 0) setForeground(C_ACCENT);
            return this;
        }
    }

    /** 高亮当前导航项：0=本地音乐 1=最近播放 2=已分离 3=AI换声 4=我的收藏 5=听歌报告（专业左栏：左 3px 主色竖条） */
    private int currentNav = 0;
    private void setNavHighlight(int active) {
        currentNav = active;
        if (navLocalItem == null || navRecentItem == null || navSplitItem == null || navAiItem == null || navFavItem == null) return;
        ((RoundedNav) navLocalItem).setActive(active == 0);
        ((RoundedNav) navRecentItem).setActive(active == 1);
        ((RoundedNav) navSplitItem).setActive(active == 2);
        ((RoundedNav) navAiItem).setActive(active == 3);
        ((RoundedNav) navFavItem).setActive(active == 4);
        if (navReportItem != null) ((RoundedNav) navReportItem).setActive(active == 5);
        if (navSmartItem != null) ((RoundedNav) navSmartItem).setActive(active == 6);
    }

    /* ---------- 播放列表右键菜单 ---------- */
    private void showSongMenu(MouseEvent e) {
        int idx = songTable.rowAtPoint(e.getPoint());
        if (idx < 0) return;
        /* 防御：把「视图行」显式转成「模型行」再取歌。
         * 当前表格没有 RowSorter（视图行=模型行），先加上转换，将来启用表头排序/过滤时也不会取错行；
         * 关键点：s 只来自「本次右键点击的行」，绝不引用全局选中/当前播放的歌曲。 */
        if (songTable.getRowSorter() != null) idx = songTable.convertRowIndexToModel(idx);
        final Song s = songTableModel.songAt(idx);
        if (s == null) return;
        songTable.setRowSelectionInterval(songTable.convertRowIndexToView(idx), songTable.convertRowIndexToView(idx));   /* 4.1.4：选中要按 view 行号 */
        debugLog("右键菜单: row=" + idx + " 歌=" + s.displayShort() + " path=" + s.path);
        JPopupMenu menu = new JPopupMenu();
        /* 4.1.4：右键菜单圆角化——自绘圆角背景 + 透明外框 */
        menu.setOpaque(false);
        menu.setBackground(Theme.col(0xFFFFFF, 0x1E242E));
        menu.setUI(new javax.swing.plaf.basic.BasicPopupMenuUI() {
            @Override public void paint(Graphics g, JComponent c) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(c.getBackground());
                g2.fillRoundRect(0, 0, c.getWidth() - 1, c.getHeight() - 1, 12, 12);
                g2.dispose();
            }
        });
        menu.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JMenuItem miPlay = new JMenuItem("播放");
        miPlay.addActionListener(ev -> {
            int i = songs.indexOf(s);
            if (i >= 0) playAt(i);
        });
        JMenuItem miFav = new JMenuItem(isFavorite(s) ? "取消收藏" : "收藏");
        miFav.addActionListener(ev -> {
            toggleFavorite(s);
            statusLabel.setText((isFavorite(s) ? "已收藏 ♥ " : "已取消收藏 ") + s.displayShort());
        });
        menu.add(miPlay);
        menu.add(miFav);
        /* 2.1 功能⑤：AI 换声 A/B 试听（AI 版 ⇄ 原声版一键对比） */
        if (s.aiSrcPath != null && !s.aiSrcPath.isEmpty()) {
            JMenuItem miAB = new JMenuItem("试听原声版（A/B 对比）");
            miAB.setToolTipText("在同一位置切回原声，和 AI 换声版对比听");
            miAB.addActionListener(ev -> {
                for (int i = 0; i < songs.size(); i++) {
                    if (songs.get(i).path.equals(s.aiSrcPath)) {
                        playAt(i);
                        statusLabel.setText("A/B 对比：已切到原声版，再右键可切回 AI 版");
                        return;
                    }
                }
            });
            menu.add(miAB);
        } else {
            String srcName = s.path.replace('\\', '/');
            int slash = srcName.lastIndexOf('/');
            String base = (slash >= 0 ? srcName.substring(slash + 1) : srcName);
            int dot = base.lastIndexOf('.');
            String stem = (dot > 0 ? base.substring(0, dot) : base);
            File aiOut = new File(AI_OUT_DIR + "\\周杰伦_" + stem + ".wav");
            if (aiOut.exists()) {
                JMenuItem miAB = new JMenuItem("试听 AI 换声版（A/B 对比）");
                miAB.setToolTipText("播放周杰伦 2004 AI 版，和原声对比听");
                miAB.addActionListener(ev -> {
                    for (int i = 0; i < songs.size(); i++) {
                        if (songs.get(i).path.equals(aiOut.getAbsolutePath())) {
                            playAt(i);
                            statusLabel.setText("A/B 对比：已切到 AI 换声版，再右键可切回原声");
                            return;
                        }
                    }
                });
                menu.add(miAB);
            }
        }
        menu.addSeparator();
        JMenuItem miDel = new JMenuItem("从播放列表移除");
        miDel.addActionListener(ev -> {
            int ci = songs.indexOf(s);
            songs.remove(s);
            listModel.removeElement(s);
            applyFilter();
            /* 修正当前播放索引，避免移除后切歌错乱/越界 */
            if (ci >= 0) {
                if (ci == currentIndex) currentIndex = -1;   /* 移除了正在播放的歌：播完自然停止 */
                else if (ci < currentIndex) currentIndex--;
            }
            statusLabel.setText("已从列表移除：" + s.displayShort());
        });
        JMenuItem miShow = new JMenuItem("在文件夹中显示");
        miShow.addActionListener(ev -> {
            try {
                new ProcessBuilder("explorer.exe", "/select," + s.path).start();
            } catch (Exception ignored) {}
        });
        JMenuItem miAi = new JMenuItem("AI 换声（周杰伦 2004）");
        miAi.setToolTipText("用 RVC 把这首歌的人声换成周杰伦 2004 巅峰期音色，完成后自动加入列表（约 3-5 分钟）");
        miAi.addActionListener(ev -> startAiCover(s));
        JMenuItem miTranscribe = new JMenuItem("自动扒谱（进编曲台）");
        miTranscribe.setToolTipText("AI 识别这首歌的旋律并转成 MIDI 音符，自动加入编曲台新轨「扒谱旋律」（优先用已分离的人声，约 1-3 分钟）");
        miTranscribe.addActionListener(ev -> startAutoTranscribe(s));
        JMenuItem miBoth = new JMenuItem("和弦+人声旋律（一键全扒）");
        miBoth.setToolTipText("先分离人声，一次跑「和弦识别 + 人声旋律提取」两套识别，完成后把紫色和弦轨 + 金色人声旋律轨同时导入编曲台（共用同一份人声与 BPM，节拍对齐；约 1-3 分钟）");
        miBoth.addActionListener(ev -> startChordMelody(s));
        JMenuItem miChord = new JMenuItem("智能和弦识别（进编曲台）");
        miChord.setToolTipText("复用 chroma 管线解析这首歌的和弦序列，一键导入编曲台新轨「和弦识别」；点击和弦块可试听，低置信和弦会标 ?（本地运算，不联网）");
        miChord.addActionListener(ev -> startChordDetect(s));
        JMenuItem miMelody = new JMenuItem("提取人声旋律（进编曲台）");
        miMelody.setToolTipText("从人声/原曲提取单音主旋律并转成 MIDI，加入编曲台新轨「人声旋律」（优先用已分离的人声，本地推理不联网，约 1-3 分钟）");
        miMelody.addActionListener(ev -> startMelodyExtract(s));
        menu.add(miDel);
        menu.addSeparator();
        menu.add(miAi);
        menu.add(miTranscribe);
        menu.add(miBoth);
        menu.add(miChord);
        menu.add(miMelody);
        menu.addSeparator();
        menu.add(miShow);
        menu.show(songTable, e.getX(), e.getY());
    }

    /* ==================== 在线搜歌（iTunes 开放接口 + lrclib 歌词，合规来源） ==================== */
    private JDialog onlineDlg = null;
    private JTextField onlineQueryField = null;
    private DefaultListModel<OnlineMusic.Hit> onlineHitModel = null;
    private JList<OnlineMusic.Hit> onlineHitList = null;
    private JLabel onlineStatus = null;
    private JProgressBar onlineBar = null;
    private java.util.List<OnlineMusic.Hit> onlineHits = new java.util.ArrayList<>();

    /** 打开「在线搜歌」对话框：输入关键词 → iTunes 搜索 → 双击试听 / 按钮下载到本地 */
    private void openOnlineSearch() {
        if (onlineDlg != null) { onlineDlg.setVisible(true); onlineDlg.toFront(); return; }
        onlineDlg = new JDialog(frame, "在线搜歌", false);
        onlineDlg.setLayout(new BorderLayout());

        /* 顶部：关键词输入 + 搜索按钮 */
        JPanel top = new JPanel(new BorderLayout(8, 0));
        top.setBorder(new EmptyBorder(12, 12, 8, 12));
        top.setBackground(C_PANEL);
        onlineQueryField = new JTextField();
        onlineQueryField.setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
        onlineQueryField.setToolTipText("输入歌名 / 歌手 / 专辑关键词，回车搜索");
        onlineQueryField.addActionListener(e -> runOnlineSearch());
        JButton goBtn = new RoundedButton("搜索", C_ACCENT);
        goBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        goBtn.addActionListener(e -> runOnlineSearch());
        top.add(onlineQueryField, BorderLayout.CENTER);
        top.add(goBtn, BorderLayout.EAST);
        onlineDlg.add(top, BorderLayout.NORTH);

        /* 中部：结果列表 */
        onlineHitModel = new DefaultListModel<>();
        onlineHitList = new JList<>(onlineHitModel);
        onlineHitList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
        onlineHitList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object value,
                    int index, boolean isSelected, boolean cellHasFocus) {
                JLabel l = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof OnlineMusic.Hit) {
                    OnlineMusic.Hit h = (OnlineMusic.Hit) value;
                    String album = (h.album == null || h.album.isEmpty()) ? "" : "  ·  " + h.album;
                    String dur = h.durationMs > 0 ? "  ·  试听 " + (h.durationMs / 1000) + "s" : "";
                    l.setText(h.display() + album + dur);
                }
                return l;
            }
        });
        onlineHitList.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2) {
                    OnlineMusic.Hit h = onlineHitList.getSelectedValue();
                    if (h != null) playOnlinePreview(h);
                }
            }
        });
        JScrollPane sp = new JScrollPane(onlineHitList);
        sp.setBorder(new EmptyBorder(0, 12, 0, 12));
        setScrollBarStyle(sp);
        onlineDlg.add(sp, BorderLayout.CENTER);

        /* 底部：状态 + 进度 + 操作按钮 */
        JPanel bottom = new JPanel(new BorderLayout(12, 0));
        bottom.setBorder(new EmptyBorder(8, 12, 12, 12));
        bottom.setBackground(C_PANEL);
        onlineStatus = new JLabel("输入关键词后点「搜索」（来源：iTunes 开放接口，可试听 30 秒）");
        onlineStatus.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        onlineStatus.setForeground(C_SUB);
        onlineBar = new JProgressBar();
        onlineBar.setIndeterminate(true);
        onlineBar.setVisible(false);
        onlineBar.setPreferredSize(new Dimension(80, 16));
        JPanel statusWrap = new JPanel(new BorderLayout(6, 0));
        statusWrap.setBackground(C_PANEL);
        statusWrap.add(onlineStatus, BorderLayout.CENTER);
        statusWrap.add(onlineBar, BorderLayout.EAST);
        bottom.add(statusWrap, BorderLayout.CENTER);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setBackground(C_PANEL);
        JButton playBtn = new RoundedButton("试听", C_ACCENT);
        playBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        playBtn.setToolTipText("播放选中的 30 秒试听片段（官方预览流）");
        playBtn.addActionListener(e -> {
            OnlineMusic.Hit h = onlineHitList.getSelectedValue();
            if (h != null) playOnlinePreview(h);
            else onlineStatus.setText("请先选中一条结果");
        });
        JButton dlBtn = new RoundedButton("下载到本地", C_ACCENT2);
        dlBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        dlBtn.setToolTipText("下载试听片段与封面到本地 downloads 目录（不提供付费曲目抓取）");
        dlBtn.addActionListener(e -> {
            OnlineMusic.Hit h = onlineHitList.getSelectedValue();
            if (h != null) downloadOnlineHit(h);
            else onlineStatus.setText("请先选中一条结果");
        });
        JButton closeBtn = new FlatTextButton("关闭", C_SUB);
        closeBtn.addActionListener(e -> onlineDlg.setVisible(false));
        btns.add(playBtn);
        btns.add(dlBtn);
        btns.add(closeBtn);
        bottom.add(btns, BorderLayout.EAST);
        onlineDlg.add(bottom, BorderLayout.SOUTH);

        onlineDlg.setSize(560, 480);
        onlineDlg.setLocationRelativeTo(frame);
        onlineDlg.setVisible(true);
    }

    /** 后台执行 iTunes 搜索 */
    private void runOnlineSearch() {
        final String q = onlineQueryField.getText();
        if (q == null || q.trim().isEmpty()) {
            onlineStatus.setText("请输入搜索关键词");
            return;
        }
        onlineBar.setVisible(true);
        onlineStatus.setText("正在搜索「" + q.trim() + "」…");
        new Thread(() -> {
            try {
                final java.util.List<OnlineMusic.Hit> hits = OnlineMusic.search(q.trim());
                javax.swing.SwingUtilities.invokeLater(() -> {
                    onlineBar.setVisible(false);
                    onlineHits.clear();
                    onlineHits.addAll(hits);
                    onlineHitModel.clear();
                    for (OnlineMusic.Hit h : hits) onlineHitModel.addElement(h);
                    if (hits.isEmpty()) {
                        onlineStatus.setText("没有搜到结果，换个关键词试试");
                    } else {
                        onlineStatus.setText("搜到 " + hits.size() + " 条（双击试听 · 选中后可下载到本地）");
                    }
                });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    onlineBar.setVisible(false);
                    onlineStatus.setText("搜索失败：请检查网络连接（" + ex.getMessage() + "）");
                });
            }
        }, "online-search").start();
    }

    /** 双击/试听：把 30 秒预览流下载到临时缓存后用 C 内核播放 */
    private void playOnlinePreview(final OnlineMusic.Hit h) {
        onlineStatus.setText("正在准备试听「" + h.display() + "」…");
        onlineBar.setVisible(true);
        new Thread(() -> {
            try {
                File dir = new File(USER_DIR, "downloads\\online");
                final File f = OnlineMusic.download(h.previewUrl, dir, "试听_" + h.artist + "_" + h.title + ".m4a");
                javax.swing.SwingUtilities.invokeLater(() -> {
                    onlineBar.setVisible(false);
                    if (f == null) {
                        onlineStatus.setText("试听失败：无法获取预览流（网络或链接问题）");
                        return;
                    }
                    statusLabel.setText("在线试听：" + h.display());
                    bottomTitle.setText(h.title);
                    bottomArtist.setText(h.artist);
                    if (AudioEngine.AVAILABLE) {
                        AudioEngine.play(f.getAbsolutePath());
                        applyVolume();
                    } else {
                        onlineStatus.setText("C 音频引擎未加载，无法播放");
                    }
                });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    onlineBar.setVisible(false);
                    onlineStatus.setText("试听失败：" + ex.getMessage());
                });
            }
        }, "online-preview").start();
    }

    /** 下载试听片段 + 封面 + 匹配歌词到本地 downloads 目录 */
    private void downloadOnlineHit(final OnlineMusic.Hit h) {
        onlineStatus.setText("正在下载「" + h.display() + "」…");
        onlineBar.setVisible(true);
        new Thread(() -> {
            final StringBuilder msg = new StringBuilder();
            File dir = new File(USER_DIR, "downloads\\online");
            try {
                /* ① 试听片段 */
                File audio = OnlineMusic.download(h.previewUrl, dir, h.artist + "_" + h.title + ".m4a");
                msg.append(audio != null ? "音频" : "音频失败");
                /* ② 封面 */
                File cover = OnlineMusic.download(h.artworkUrl, dir, h.artist + "_" + h.title + ".jpg");
                if (cover != null) msg.append(" · 封面");
                /* ③ 歌词（尽力匹配，找不到不报错） */
                OnlineMusic.LyricResult lr = OnlineMusic.fetchLyric(h.title, h.artist, h.durationMs);
                if (lr.found) {
                    String lrcText = lr.lrc != null ? lr.lrc : lr.plain;
                    File lrcFile = new File(dir, h.artist + "_" + h.title + ".lrc");
                    try (OutputStreamWriter w = new OutputStreamWriter(
                            new FileOutputStream(lrcFile), StandardCharsets.UTF_8)) {
                        w.write(lrcText);
                    }
                    msg.append(" · 歌词");
                }
            } catch (Exception ex) {
                msg.append("（" + ex.getMessage() + "）");
            }
            final String done = msg.toString();
            javax.swing.SwingUtilities.invokeLater(() -> {
                onlineBar.setVisible(false);
                onlineStatus.setText("下载完成（" + dir.getAbsolutePath() + "）：" + done);
                statusLabel.setText("在线下载完成：" + h.display());
            });
        }, "online-download").start();
    }

    /* ---- AI 换声：后台跑 ai_covers.py，完了自动加进列表直接播 ---- */
    private void startAiCover(Song s) {
        if (aiWorking) {
            statusLabel.setText("AI 换声进行中，请稍候…");
            return;
        }
        File aiScript = new File(AI_COVERS);
        if (!aiScript.isFile()) {
            String msg = "AI 换声引擎未安装：缺少 " + AI_COVERS + "（把 ai-vocal 目录放到安装根即可）";
            statusLabel.setText(msg);
            setStatus(msg, 1);
            return;
        }
        File modelFile = new File(AI_BASE + "\\rvc\\assets\\weights\\" + AI_MODEL);
        if (!modelFile.exists()) {
            statusLabel.setText("缺少周杰伦模型 jay2004.pth！请放入 " + AI_BASE + "\\rvc\\assets\\weights\\");
            setStatus("缺少周杰伦模型 jay2004.pth！请放入 " + AI_BASE + "\\rvc\\assets\\weights\\", 1);
            return;
        }
        if (!pyHasModule(RVC_PY, "torch")) {
            String msg = "AI 换声需要 PyTorch：当前 Python 没装 torch（请用「AI 完整版」包，或 pip install torch）";
            statusLabel.setText(msg);
            setStatus(msg, 1);
            return;
        }
        aiWorking = true;
        statusLabel.setText("AI 换声中（周杰伦 2004 音色演唱：" + s.displayShort() + "）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    ProcessBuilder pb = new ProcessBuilder(RVC_PY, AI_COVERS,
                            "--song", s.path, "--singer", "周杰伦",
                            "--model-file", AI_MODEL, "--index-file", AI_INDEX,
                            "--pitch", "0", "--full");
                    pb.directory(new File(AI_WORK_DIR));
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    drainWithProgress(p);
                    return p.waitFor();
                } catch (Exception e) {
                    return -99;
                }
            }
            @Override protected void done() {
                aiWorking = false;
                try {
                    int code = get();
                    /* 成品：ai_covers.py 输出 <输出目录>/周杰伦_<歌名>.wav */
                    String srcName = s.path.replace('\\', '/');
                    int slash = srcName.lastIndexOf('/');
                    String base = (slash >= 0 ? srcName.substring(slash + 1) : srcName);
                    int dot = base.lastIndexOf('.');
                    String stem = (dot > 0 ? base.substring(0, dot) : base);
                    File out = new File(AI_OUT_DIR + "\\周杰伦_" + stem + ".wav");
                    if (code == 0 && out.exists()) {
                        addAiResultToList(out, s);
                        statusLabel.setText("AI 换声完成：" + out.getName());
                    } else {
                        statusLabel.setText("AI 换声失败（详见 " + AI_BASE + " 日志），已保持原样");
                        setStatus("AI 换声失败（详见 " + AI_BASE + " 日志），已保持原样", 2);
                    }
                } catch (Exception e) {
                    statusLabel.setText("AI 换声异常：" + e.getMessage());
                    setStatus("AI 换声异常：" + e.getMessage(), 2);
                }
            }
        }.execute();
    }

    /* ---- 列表一键自动扒谱：拿这首歌（优先用已分离的人声）跑 Basic Pitch，MIDI 自动落进编曲台 ----
     * 结果按歌曲 MD5 存在 transcribed 目录：扒过的歌再点 = 秒开已有结果，不重复跑 ---- */
    private static final String TRANS_DIR = USER_DIR + "\\transcribed";
    private static final String TRANS_SCRIPT = BASE_DIR + "\\src\\python\\transcribe.py";
    private volatile boolean transcribing = false;
    private volatile Song pendingBothTranscribe = null;   /* 分离完成后自动继续「人声+旋律」双扒 */
    private volatile Song pendingMelodyExtract = null;    /* 分离完成后自动继续「人声旋律」提取 */
    private void startAutoTranscribe(Song s) {
        debugLog(">>> 自动扒谱: 歌=" + s.displayShort() + " path=" + s.path);
        if (transcribing) {
            statusLabel.setText("自动扒谱进行中（当前有扒谱任务未完成），请稍候…");
            return;
        }
        /* 音频源优先级：已分离人声（旋律干净）→ 转码缓存 WAV → 原文件 */
        File candidate = vocalCacheFile(s);
        if (!candidate.exists()) candidate = new File(cacheName(s.path));
        if (!candidate.exists()) candidate = new File(s.path);
        if (!candidate.exists()) {
            statusLabel.setText("找不到可扒谱的音频：" + s.displayShort());
            setStatus("找不到可扒谱的音频：" + s.displayShort(), 1);
            return;
        }
        final File src = candidate;
        /* 已扒过：直接打开存档 MIDI，秒开不重跑 */
        final File saved = new File(TRANS_DIR + "\\" + md5Hex(s.path) + ".mid");
        if (saved.exists()) {
            openComposer();
            composerPanel.importMidi(saved, src);
            statusLabel.setText("这首歌已扒过谱，直接打开编曲台结果（" + s.displayShort() + "）");
            return;
        }
        transcribing = true;
        statusLabel.setText("自动扒谱中（AI 识别旋律：" + s.displayShort() + "）…");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    File midi = new File(System.getProperty("java.io.tmpdir"),
                            "transcribe_" + System.currentTimeMillis() + ".mid");
                    ProcessBuilder pb = new ProcessBuilder(BASIC_PY,  /* Basic Pitch 装在系统 Python311 */
                            TRANS_SCRIPT,
                            "--in", src.getAbsolutePath(), "--out", midi.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    String log = readAll(p.getInputStream());
                    int code = p.waitFor();
                    return (code == 0 && midi.exists()) ? midi.getAbsolutePath() : null;
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void done() {
                transcribing = false;
                try {
                    String midiPath = get();
                    if (midiPath != null) {
                        /* 存档到 transcribed，之后直接秒开不再重跑 */
                        try {
                            new File(TRANS_DIR).mkdirs();
                            java.nio.file.Files.copy(new File(midiPath).toPath(),
                                    saved.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } catch (Exception ignored) {}
                        openComposer();
                        composerPanel.importMidi(new File(midiPath), src);
                        statusLabel.setText("自动扒谱完成：" + s.displayShort() + " → 编曲台「扒谱旋律」");
                    } else {
                        statusLabel.setText("自动扒谱失败（Basic Pitch 未装好或音频异常），已保持原样");
                        setStatus("自动扒谱失败（Basic Pitch 未装好或音频异常），已保持原样", 2);
                    }
                } catch (Exception e) {
                    statusLabel.setText("自动扒谱异常：" + e.getMessage());
                    setStatus("自动扒谱异常：" + e.getMessage(), 2);
                }
            }
        }.execute();
    }

    /* ---- 智能和弦识别：chord_detect.py（复用 bpm_detect 的 chroma 管线）→ JSON → 编曲台「和弦识别」轨 ----
     * 结果双写：① 元数据缓存 music_meta.json（chordCache，重启不丢）② chords/<md5>.json 持久化，右键秒开不重跑 ---- */
    private void startChordDetect(Song s) {
        if (!AI_ENABLED) { statusLabel.setText("AI 总开关已关闭（顶栏「AI 开/关」），请先开启再和弦识别"); return; }
        debugLog(">>> 和弦识别: 歌=" + s.displayShort() + " path=" + s.path);
        if (chordWorking) {
            statusLabel.setText("和弦识别进行中（当前有识别任务未完成），请稍候…");
            return;
        }
        /* ① 内存元数据缓存已存过 → 直接秒开 */
        java.util.List<ComposerPanel.DetectedChord> cached;
        synchronized (chordCache) { cached = chordCache.get(s.path); }
        if (cached != null && !cached.isEmpty()) {
            openComposer();
            composerPanel.importChords(cached, null);
            statusLabel.setText("这首歌已有和弦识别结果，直接打开编曲台（" + s.displayShort() + "）");
            return;
        }
        /* ② chords/<md5>.json 已存在 → 读入内存缓存后秒开 */
        final File savedJson = new File(CHORD_DIR + "\\" + md5Hex(s.path) + ".json");
        if (savedJson.exists()) {
            java.util.List<ComposerPanel.DetectedChord> fromDisk = readChordJson(savedJson);
            if (fromDisk != null && !fromDisk.isEmpty()) {
                synchronized (chordCache) { chordCache.put(s.path, fromDisk); }
                saveMetaCache();
                openComposer();
                composerPanel.importChords(fromDisk, null);
                statusLabel.setText("这首歌已有和弦识别结果，直接打开编曲台（" + s.displayShort() + "）");
                return;
            }
        }
        /* 音频源优先级：已分离人声（和弦干净）→ 转码缓存 WAV → 原文件 */
        File candidate = vocalCacheFile(s);
        if (!candidate.exists()) candidate = new File(cacheName(s.path));
        if (!candidate.exists()) candidate = new File(s.path);
        if (!candidate.exists()) {
            statusLabel.setText("找不到可识别的音频：" + s.displayShort());
            return;
        }
        final File src = candidate;
        chordWorking = true;
        statusLabel.setText("和弦识别中（解析 chroma：" + s.displayShort() + "）…");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    new File(CHORD_DIR).mkdirs();
                    java.util.List<String> cmd = new java.util.ArrayList<>();
                    cmd.add(CHORD_PY); cmd.add(CHORD_SCRIPT);
                    cmd.add("--in"); cmd.add(src.getAbsolutePath());
                    cmd.add("--ffmpeg"); cmd.add(FFMPEG);
                    cmd.add("--out"); cmd.add(savedJson.getAbsolutePath());
                    /* 纯人声输入时能量自相关 BPM 不可靠，优先用原曲已知 BPM */
                    Double knownBpm;
                    synchronized (bpmCache) { knownBpm = bpmCache.get(s.path); }
                    if (knownBpm != null && knownBpm > 0) { cmd.add("--bpm"); cmd.add(String.valueOf(knownBpm)); }
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    readAll(p.getInputStream());
                    int code = p.waitFor();
                    return (code == 0 && savedJson.exists()) ? savedJson.getAbsolutePath() : null;
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void done() {
                chordWorking = false;
                try {
                    String jsonPath = get();
                    if (jsonPath != null) {
                        java.util.List<ComposerPanel.DetectedChord> list = readChordJson(new File(jsonPath));
                        if (list != null && !list.isEmpty()) {
                            /* 结果存入元数据缓存（music_meta.json），重启不丢 */
                            synchronized (chordCache) { chordCache.put(s.path, list); }
                            saveMetaCache();
                            openComposer();
                            composerPanel.importChords(list, src);
                            int low = 0;
                            for (ComposerPanel.DetectedChord c : list) if (c.low_conf) low++;
                            statusLabel.setText("和弦识别完成：" + s.displayShort() + " → 编曲台「和弦识别」"
                                    + (low > 0 ? "（" + low + " 个低置信已标记 ?）" : ""));
                        } else {
                            statusLabel.setText("和弦识别失败（音频异常或无人声伴奏，请换清晰版本重试）");
                            setStatus("和弦识别失败（音频异常或无人声伴奏，请换清晰版本重试）", 2);
                        }
                    } else {
                        statusLabel.setText("和弦识别失败（chord_detect.py 未跑通，请检查 numpy/ffmpeg）");
                        setStatus("和弦识别失败（chord_detect.py 未跑通，请检查 numpy/ffmpeg）", 2);
                    }
                } catch (Exception e) {
                    statusLabel.setText("和弦识别异常：" + e.getMessage());
                    setStatus("和弦识别异常：" + e.getMessage(), 2);
                }
            }
        }.execute();
    }

    /** 读取 chord_detect.py 的 JSON（顶层 {ok,bpm,key,chords:[...]}），失败/空返回 null */
    private static java.util.List<ComposerPanel.DetectedChord> readChordJson(File f) {
        try {
            if (!f.exists()) return null;
            String t = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            ComposerPanel.ChordResult res = new com.google.gson.Gson().fromJson(t, ComposerPanel.ChordResult.class);
            if (res == null || !res.ok || res.chords == null || res.chords.isEmpty()) return null;
            return res.chords;
        } catch (Exception e) {
            return null;
        }
    }

    /* ---- 人声旋律 MIDI 提取：melody_detect.py（Basic Pitch contour → 单音旋律 MIDI）→ 编曲台「人声旋律」轨 ----
     * 结果双写：① 元数据缓存 music_meta.json（melodyCache，重启不丢）② melodies/<md5>.json + <md5>.mid 持久化，右键秒开不重跑 ---- */
    private void startMelodyExtract(Song s) {
        debugLog(">>> 人声旋律提取: 歌=" + s.displayShort() + " path=" + s.path);
        if (!AI_ENABLED) { statusLabel.setText("AI 总开关已关闭（顶栏「AI 开/关」），请先开启再提取旋律"); return; }
        if (melodyWorking) {
            statusLabel.setText("人声旋律提取进行中（当前有提取任务未完成），请稍候…");
            return;
        }
        final File savedJson = new File(MELODY_DIR + "\\" + md5Hex(s.path) + ".json");
        final File savedMidi = new File(MELODY_DIR + "\\" + md5Hex(s.path) + ".mid");
        /* ① 内存元数据缓存已存过 → 直接秒开 */
        MelodyMeta cached;
        synchronized (melodyCache) { cached = melodyCache.get(s.path); }
        if (cached != null && cached.midi != null && new File(USER_DIR, cached.midi).exists()) {
            openComposer();
            composerPanel.importMidi(new File(USER_DIR, cached.midi), audioSrc(s), "人声旋律", new java.awt.Color(0xFF, 0xC9, 0x6B), true);
            statusLabel.setText("这首歌已提取过人声旋律，直接打开编曲台（" + s.displayShort() + " · " + cached.notes + " 音）");
            return;
        }
        /* ② melodies/<md5>.json 已存在 → 读入内存缓存后秒开 */
        if (savedJson.exists() && savedMidi.exists()) {
            MelodyMeta fromDisk = readMelodyJson(savedJson);
            if (fromDisk != null && fromDisk.midi != null) {
                synchronized (melodyCache) { melodyCache.put(s.path, fromDisk); }
                saveMetaCache();
                openComposer();
                composerPanel.importMidi(savedMidi, audioSrc(s), "人声旋律", new java.awt.Color(0xFF, 0xC9, 0x6B), true);
                statusLabel.setText("这首歌已提取过人声旋律，直接打开编曲台（" + s.displayShort() + " · " + fromDisk.notes + " 音）");
                return;
            }
        }
        /* 音频源优先级：已分离人声（旋律干净）→ 转码缓存 WAV → 原文件 */
        File candidate = vocalCacheFile(s);
        if (!candidate.exists()) {
            /* 人声分离缓存：先分离（首次大概 2-5 分钟），完成后自动提取旋律；
             * 对原曲直接提取会混进低频伴奏，人声旋律效果差，所以必须走分离。 */
            pendingMelodyExtract = s;
            statusLabel.setText("先分离人声（首次约 2-5 分钟），完成后自动提取旋律：" + s.displayShort());
            startVocalSplit(s);
            return;
        }
        if (!candidate.exists()) candidate = new File(cacheName(s.path));
        if (!candidate.exists()) candidate = new File(s.path);
        if (!candidate.exists()) {
            statusLabel.setText("找不到可提取旋律的音频：" + s.displayShort());
            return;
        }
        final File src = candidate;
        melodyWorking = true;
        statusLabel.setText("人声旋律提取中（AI 识别主旋律：" + s.displayShort() + "）…");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    File tmpMidi = new File(System.getProperty("java.io.tmpdir"),
                            "melody_" + System.currentTimeMillis() + ".mid");
                    new File(MELODY_DIR).mkdirs();
                    java.util.List<String> cmd = new java.util.ArrayList<>();
                    cmd.add(BASIC_PY);                    /* Basic Pitch 装在系统 Python311 */
                    cmd.add(MELODY_SCRIPT);
                    cmd.add("--in"); cmd.add(src.getAbsolutePath());
                    cmd.add("--out"); cmd.add(tmpMidi.getAbsolutePath());
                    cmd.add("--json"); cmd.add(savedJson.getAbsolutePath());
                    cmd.add("--ffmpeg"); cmd.add(FFMPEG);
                    Double knownBpm;
                    synchronized (bpmCache) { knownBpm = bpmCache.get(s.path); }
                    if (knownBpm != null && knownBpm > 0) { cmd.add("--bpm"); cmd.add(String.valueOf(knownBpm)); }
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    readAll(p.getInputStream());
                    int code = p.waitFor();
                    if (code == 0 && savedJson.exists() && tmpMidi.exists()) {
                        /* 存档 MIDI 到 melodies（与 JSON 同 key），之后秒开不重跑 */
                        try {
                            java.nio.file.Files.copy(tmpMidi.toPath(), savedMidi.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            return savedMidi.getAbsolutePath();
                        } catch (Exception e) { return null; }
                    }
                    return null;
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void done() {
                melodyWorking = false;
                try {
                    String midiPath = get();
                    if (midiPath != null) {
                        MelodyMeta meta = readMelodyJson(savedJson);
                        if (meta != null && meta.midi != null) {
                            /* 结果存入元数据缓存（music_meta.json），重启不丢 */
                            synchronized (melodyCache) { melodyCache.put(s.path, meta); }
                            saveMetaCache();
                            openComposer();
                            composerPanel.importMidi(new File(midiPath), src, "人声旋律", new java.awt.Color(0xFF, 0xC9, 0x6B), true);
                            statusLabel.setText("人声旋律提取完成：" + s.displayShort() + " → 编曲台「人声旋律」"
                                    + "（" + meta.notes + " 音 · BPM " + Math.round(meta.bpm) + "）");
                        } else {
                            statusLabel.setText("人声旋律提取失败（音频异常或无人声，请换清晰版本重试）");
                            setStatus("人声旋律提取失败（音频异常或无人声，请换清晰版本重试）", 2);
                        }
                    } else {
                        statusLabel.setText("人声旋律提取失败（melody_detect.py 未跑通，请检查 Python311/basic_pitch）");
                        setStatus("人声旋律提取失败（melody_detect.py 未跑通，请检查 Python311/basic_pitch）", 2);
                    }
                } catch (Exception e) {
                    statusLabel.setText("人声旋律提取异常：" + e.getMessage());
                    setStatus("人声旋律提取异常：" + e.getMessage(), 2);
                }
            }
        }.execute();
    }

    /** 读取 melody_detect.py 的 JSON（顶层 {ok,bpm,key,midi,noteCount}），失败返回 null */
    private static MelodyMeta readMelodyJson(File f) {
        try {
            if (!f.exists()) return null;
            String t = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(t).getAsJsonObject();
            if (o == null || !o.get("ok").getAsBoolean()) return null;
            MelodyMeta m = new MelodyMeta();
            m.bpm = o.has("bpm") ? o.get("bpm").getAsDouble() : 0;
            m.notes = o.has("noteCount") ? o.get("noteCount").getAsInt() : 0;
            /* midi 相对 USER_DIR 存（JsonParser 拿不到绝对路径时的约定：JSON 里存的是绝对路径，转相对便于重启迁移） */
            String midiAbs = o.has("midi") ? o.get("midi").getAsString() : null;
            if (midiAbs == null) return null;
            m.midi = midiAbs.startsWith(USER_DIR) ? midiAbs.substring(USER_DIR.length() + 1) : midiAbs;
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    /** 获取这首歌的可用音频源（与和弦/扒谱同一优先级：人声缓存 → 转码缓存 → 原文件） */
    private File audioSrc(Song s) {
        File c = vocalCacheFile(s);
        if (!c.exists()) c = new File(cacheName(s.path));
        if (!c.exists()) c = new File(s.path);
        return c.exists() ? c : null;
    }

    /* ---- 「和弦识别 + 人声旋律」一键全扒：一次右键跑两套识别，两条轨一次导入 ----
     * 底层两套独立运算：chord_detect.py（chroma 和弦）+ melody_detect.py（Basic Pitch 人声旋律）。
     * 共用同一份分离后的人声音频；BPM 以 chord_detect 输出为准传给 melody_detect，节拍坐标天然对齐。
     * 识别过的轨走缓存秒开，缺哪条补哪条；保留「自动扒谱(Basic Pitch)」「智能和弦识别」「提取人声旋律」单独入口。 ---- */
    private void startChordMelody(Song s) {
        debugLog(">>> 和弦+旋律一键全扒: 歌=" + s.displayShort() + " path=" + s.path);
        opLog("一键全扒（和弦+人声旋律）：" + s.displayShort());
        if (!AI_ENABLED) { statusLabel.setText("AI 总开关已关闭（顶栏「AI 开/关」），请先开启再一键全扒"); return; }
        if (melodyWorking || chordWorking) {
            statusLabel.setText("已有和弦识别/旋律提取任务进行中，请稍候…");
            return;
        }
        final File chordJson = new File(CHORD_DIR + "\\" + md5Hex(s.path) + ".json");
        final File melodyJson = new File(MELODY_DIR + "\\" + md5Hex(s.path) + ".json");
        final File melodyMidi = new File(MELODY_DIR + "\\" + md5Hex(s.path) + ".mid");
        /* ① 两条轨都已有结果 → 一次秒开导入 */
        java.util.List<ComposerPanel.DetectedChord> chords = cachedChords(s, chordJson);
        MelodyMeta melody = cachedMelody(s, melodyJson, melodyMidi);
        if (chords != null && melody != null) {
            openComposer();
            composerPanel.importChords(chords, null);
            composerPanel.importMidi(melodyMidi, audioSrc(s), "人声旋律", new java.awt.Color(0xFF, 0xC9, 0x6B), true);
            statusLabel.setText("这首歌已识别过（和弦 + " + melody.notes + " 音旋律），直接打开编曲台（" + s.displayShort() + "）");
            return;
        }
        /* ② 无人声分离缓存：先分离（首次约 2-5 分钟），完成后自动续跑本合并流程 */
        File vocal = vocalCacheFile(s);
        if (!vocal.exists()) {
            pendingBothTranscribe = s;                 /* 分离完成自动继续和弦+旋律 */
            statusLabel.setText("先分离人声（首次约 2-5 分钟）…完成后自动扒「和弦+人声旋律」");
            startVocalSplit(s);
            return;
        }
        final File src = vocal;
        final boolean needChord = chords == null;
        final boolean needMelody = melody == null;
        if (needChord) chordWorking = true;
        if (needMelody) melodyWorking = true;
        statusLabel.setText("和弦+旋律一键全扒中（" + s.displayShort() + "）…");
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    Double bpm = null;
                    synchronized (bpmCache) { bpm = bpmCache.get(s.path); }
                    boolean chordOk = !needChord;    /* 已有缓存 = 视为成功，本次不重跑 */
                    boolean melodyOk = !needMelody;
                    /* ① 和弦（chroma，秒级）：输出 BPM 供旋律对齐；纯人声输入时自测 BPM 不可靠，
                     * 优先用原曲已知 BPM（bpmCache），两套识别共用同一个 BPM，节拍坐标天然对齐。
                     * 和弦失败不中断：旋律照常跑，done() 里成功项照常导入。 */
                    if (needChord) {
                        new File(CHORD_DIR).mkdirs();
                        java.util.List<String> cmd = new java.util.ArrayList<>();
                        cmd.add(CHORD_PY); cmd.add(CHORD_SCRIPT);
                        cmd.add("--in"); cmd.add(src.getAbsolutePath());
                        cmd.add("--ffmpeg"); cmd.add(FFMPEG);
                        cmd.add("--out"); cmd.add(chordJson.getAbsolutePath());
                        if (bpm != null && bpm > 0) { cmd.add("--bpm"); cmd.add(String.valueOf(bpm)); }
                        ProcessBuilder pb = new ProcessBuilder(cmd);
                        pb.redirectErrorStream(true);
                        Process p = pb.start();
                        readAll(p.getInputStream());
                        if (p.waitFor() == 0 && chordJson.exists()) {
                            chordOk = true;
                            ComposerPanel.ChordResult cr = new com.google.gson.Gson().fromJson(
                                    new String(java.nio.file.Files.readAllBytes(chordJson.toPath()), StandardCharsets.UTF_8),
                                    ComposerPanel.ChordResult.class);
                            if (cr != null && cr.bpm > 0) bpm = cr.bpm;
                        }
                    }
                    /* ② 人声旋律（Basic Pitch，约 20-40s）：用同一 BPM 对齐拍坐标 */
                    if (needMelody) {
                        File tmpMidi = new File(System.getProperty("java.io.tmpdir"),
                                "melody_" + System.currentTimeMillis() + ".mid");
                        new File(MELODY_DIR).mkdirs();
                        java.util.List<String> cmd = new java.util.ArrayList<>();
                        cmd.add(BASIC_PY); cmd.add(MELODY_SCRIPT);
                        cmd.add("--in"); cmd.add(src.getAbsolutePath());
                        cmd.add("--out"); cmd.add(tmpMidi.getAbsolutePath());
                        cmd.add("--json"); cmd.add(melodyJson.getAbsolutePath());
                        cmd.add("--ffmpeg"); cmd.add(FFMPEG);
                        if (bpm != null && bpm > 0) { cmd.add("--bpm"); cmd.add(String.valueOf(bpm)); }
                        ProcessBuilder pb = new ProcessBuilder(cmd);
                        pb.redirectErrorStream(true);
                        Process p = pb.start();
                        readAll(p.getInputStream());
                        if (p.waitFor() == 0 && melodyJson.exists() && tmpMidi.exists()) {
                            java.nio.file.Files.copy(tmpMidi.toPath(), melodyMidi.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            melodyOk = true;
                        }
                    }
                    return (chordOk && melodyOk) ? "ok" : (chordOk || melodyOk) ? "partial" : null;
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void done() {
                if (needChord) chordWorking = false;
                if (needMelody) melodyWorking = false;
                try {
                    get();
                    /* 谁成功导谁：成功项正常落轨，失败项状态栏点名，可单独重试 */
                    java.util.List<ComposerPanel.DetectedChord> ch = cachedChords(s, chordJson);
                    MelodyMeta me = cachedMelody(s, melodyJson, melodyMidi);
                    boolean haveChord = ch != null;
                    boolean haveMelody = me != null;
                    if (haveChord || haveMelody) {
                        openComposer();
                        if (haveChord) composerPanel.importChords(ch, src);
                        if (haveMelody) composerPanel.importMidi(melodyMidi, src, "人声旋律", new java.awt.Color(0xFF, 0xC9, 0x6B), true);
                        if (haveChord && haveMelody) {
                            int low = 0;
                            for (ComposerPanel.DetectedChord c : ch) if (c.low_conf) low++;
                            statusLabel.setText("和弦+旋律完成：" + s.displayShort() + " → 编曲台「和弦识别 + 人声旋律」"
                                    + (low > 0 ? "（" + low + " 个低置信已标记 ?）" : ""));
                        } else {
                            setStatus("部分完成：" + s.displayShort()
                                    + (haveChord ? " 和弦识别轨✓" : "（和弦识别异常，未导入）")
                                    + (haveMelody ? " 人声旋律轨✓" : "（旋律提取异常，未导入）")
                                    + "，可单独重试异常项", 1);
                        }
                    } else {
                        setStatus("和弦+旋律识别失败（脚本未跑通，请检查 Python311/numpy/basic_pitch）", 2);
                    }
                } catch (Exception e) {
                    setStatus("和弦+旋律识别异常：" + e.getMessage(), 2);
                }
            }
        }.execute();
    }

    /** 读和弦缓存：内存优先，其次盘上 JSON（读回写内存），都没有返回 null */
    private java.util.List<ComposerPanel.DetectedChord> cachedChords(Song s, File json) {
        synchronized (chordCache) {
            java.util.List<ComposerPanel.DetectedChord> c = chordCache.get(s.path);
            if (c != null && !c.isEmpty()) return c;
        }
        java.util.List<ComposerPanel.DetectedChord> fromDisk = readChordJson(json);
        if (fromDisk != null && !fromDisk.isEmpty()) {
            synchronized (chordCache) { chordCache.put(s.path, fromDisk); }
            saveMetaCache();
        }
        return fromDisk;
    }

    /** 读人声旋律缓存：内存优先，其次盘上 JSON+MIDI（读回写内存），都没有返回 null */
    private MelodyMeta cachedMelody(Song s, File json, File midi) {
        synchronized (melodyCache) {
            MelodyMeta m = melodyCache.get(s.path);
            if (m != null && m.midi != null && new File(USER_DIR, m.midi).exists()) return m;
        }
        if (json.exists() && midi.exists()) {
            MelodyMeta fromDisk = readMelodyJson(json);
            if (fromDisk != null && fromDisk.midi != null) {
                synchronized (melodyCache) { melodyCache.put(s.path, fromDisk); }
                saveMetaCache();
                return fromDisk;
            }
        }
        return null;
    }

    /** AI 换声成品入列（去重后加入列表并直接播放） */
    private void addAiResultToList(File out, Song src) {
        String low = out.getAbsolutePath().toLowerCase();
        for (Song x : songs) if (x.path.toLowerCase().equals(low)) return;   /* 已在列表 */
        Song ns = new Song();
        ns.path = out.getAbsolutePath();
        ns.title = src.title;                    /* 歌名列保留原歌名 */
        ns.artist = "周杰伦（2004 AI）";           /* 歌手列标记 AI 周杰伦，便于归类 */
        ns.aiSrcPath = src.path;                 /* 2.1 功能⑤：记住原曲，A/B 试听一键切回 */
        ns.format = "wav";
        ns.duration = 0;
        songs.add(ns);
        listModel.addElement(ns);
        applyFilter();
        playAt(songs.size() - 1);
    }

    private RoundedButton eqModeBtn;          /* 音效模式按钮（弹出菜单选择预设） */
    private RoundedButton vocalBtn;               /* AI 人声分离按钮 */
    private volatile boolean vocalMode = false;
    private volatile boolean instMode = false;
    private volatile String vocalWavPath = null;  /* 当前人声 wav */
    private volatile boolean splitBusy = false;
    private Song pipelineSong = null;        /* 全分离流水线：当前正在分离哪首 */
    private int pipelineStep = 0;            /* 0=待命 1=伴奏完成待分离乐器 2=乐器完成待分离人声 3=全部完成 */     /* 所有 Demucs 分离共用总闸：同一时刻只跑一个，防跨模式双开 */
    private volatile boolean vocalWorking = false;/* 分离进行中防重入 */
    private RoundedButton instBtn;                /* 乐器模式（AI 去人声）按钮 */
        private volatile String instWavPath = null;   /* 当前伴奏 wav */
    private volatile boolean instWorking = false; /* 分离进行中防重入 */
    private RoundedButton mixBtn;                 /* 混音台按钮（4轨独立音量） */
    private javax.swing.JFrame mixDialog;         /* 混音台·分离调音窗（6 轨通道条，4.0.1 独立成窗） */
    private javax.swing.JFrame mixFxDialog;       /* 混音台·效果调音窗（4.0.1：全部效果参数独立成窗） */
    private JPanel mixLowerBox;                   /* 效果调音窗内容（延迟/压缩/降噪/母带/EQ） */
    private JPanel mixSouthBox;                   /* 效果调音窗底部（预设/效果/导出按钮） */
    private final VFader[] mixSliders = new VFader[MIX_N];   /* 3.0：专业渐变推子（0-1 → 0-200%） */
    private final javax.swing.JLabel[] mixValLabels = new javax.swing.JLabel[MIX_N];
    /* V3：混音台内嵌 EQ（5 段，与主界面 eqSliders 双向联动） */
    private final javax.swing.JSlider[] mixEqSliders = new javax.swing.JSlider[10];
    private final javax.swing.JLabel[] mixEqValLabels = new javax.swing.JLabel[10];
    private volatile boolean mixEqSyncing = false;   /* 双向同步防重入 */
    private final Knob[] mixPans = new Knob[MIX_N];  /* 3.0：声像旋钮（0-1 → -100..100） */
    private final javax.swing.JLabel[] mixPanLabels = new javax.swing.JLabel[MIX_N];
    private final javax.swing.JToggleButton[] mixSoloBtns = new javax.swing.JToggleButton[MIX_N]; /* V2：独奏 */
    private final javax.swing.JToggleButton[] mixMuteBtns = new javax.swing.JToggleButton[MIX_N]; /* V2：静音 */
    private javax.swing.JSlider mixReverbSlider;  /* V2：人声混响 0-100 */
    private javax.swing.JSlider mixDelaySlider;   /* V2：人声对拍 -300..300 ms（正=人声晚出） */
    private javax.swing.JToggleButton mixLoudToggle; /* V2：响度先统一开关 */
    private volatile boolean mixLoudOn = false;
    private final double[] mixLoudGains = new double[MIX_N];  /* V2：4 轨响度归一增益（1.0=不动） */
    private javax.swing.JToggleButton mixLiveToggle;  /* V2：实时预览开关（滑杆松手自动重混） */
    private javax.swing.Timer mixLiveTimer;           /* 防抖定时器：800ms 无操作才重混 */
    private volatile boolean mixRendering = false;    /* 混音进行中防重入 */
    private javax.swing.JToggleButton mixLoopToggle;  /* V2：混音台单曲循环开关 */
    private PlayMode mixPrevMode = null;              /* 进混音台前的播放模式（退出时恢复） */
    private javax.swing.JSlider mixSeek;              /* V2：混音台内进度条（调音时也能跳进度） */
    private javax.swing.JLabel mixTimeL;              /* 当前位置/总时长 */
    private volatile boolean mixSeeking = false;      /* 拖动中不刷新滑杆 */
    private final java.util.Map<String, String> mixPresets = new java.util.HashMap<>(); /* V2：自定义预设名→JSON */
    private final java.util.List<String> mixPresetNames = new java.util.ArrayList<>();  /* 预设顺序 */
    private JPanel mixPresetPanel;                /* 预设按钮行（动态刷新） */
    private WavePanel mixWave;                    /* 混音台四轨波形 */
    private static final String[] MIX_NAMES = {"人声", "鼓", "贝斯", "旋律", "吉他", "钢琴"};
    private static final String[] MIX_STEMS = {"vocals", "drums", "bass", "other", "guitar", "piano"};
    private static final int MIX_N = 6;   /* 混音台轨数（6 轨模型：多吉他/钢琴） */
    /* 混音台 4.0：过载告警记录（小4） */
    private JLabel mixClipLight;          /* MASTER 过载指示灯 */
    private JLabel mixClipStatus;         /* 过载告警状态行 */
    private int mixClipCount = 0;
    private boolean mixClipActive = false;
    private long mixClipLast = 0;
    /* 混音台 4.0：效果器链 2.0（大1）失真/滤波/相位反转 */
    private JSlider mixFxDrive;
    private JComboBox<String> mixFxFilter;
    private JSlider mixFxCutoff;
    private JToggleButton mixFxPhase;
    private boolean mixFxOn = false;
    /* 混音台 4.0：侧链压缩系统（大6）ducking */
    private JComboBox<String> mixScTrigger;
    private JSlider mixScThresh;
    private JSlider mixScAtt;
    private JSlider mixScRel;
    private JSlider mixScDepth;
    private boolean mixScOn = false;
    /* 混音台 4.0：推子自定义配色（小2）+ 频谱监测面板（大4） */
    private final Color[] mixChanCols = {new Color(0x35, 0xC2, 0x7C), new Color(0xF0, 0x9A, 0x3E),
            new Color(0xA0, 0x6E, 0xF0), new Color(0x4A, 0xA8, 0xF0),
            new Color(0xF2, 0xC5, 0x3B), new Color(0x2E, 0xC9, 0xC9)};
    private final int[] mixChanColorIdx = {0, 1, 2, 3, 4, 5};
    private final JPanel[] mixChanPanels = new JPanel[MIX_N];
    private MixSpectrumPanel mixSpecPanel;
    /* 混音台 4.0：总线矩阵进阶版（大2）——每轨可分配主/组A/组B，编组总线独立推子 */
    private final JComboBox<String>[] mixBusCombos = new JComboBox[MIX_N];
    private VFader mixBusAVol;
    private VFader mixBusBVol;
    private JLabel mixBusAVolL;
    private JLabel mixBusBVolL;
    private LevelMeter mixBusAMeter;
    private LevelMeter mixBusBMeter;

    /** 4.0 大4：混音台频谱监测面板（32 段实时频谱条，数据来自 C 内核 getSpectrum） */
    class MixSpectrumPanel extends JPanel {
        private final float[] bars = new float[32];
        private final Color[] grad = new Color[32];
        MixSpectrumPanel() {
            setOpaque(false);
            for (int i = 0; i < 32; i++) {
                int r = 0x31 + (i * 2) / 3;
                int g = 0xC2 - (i * 2) / 3;
                grad[i] = new Color(Math.min(255, r), Math.max(60, g), 0x6E);
            }
        }
        void setData(float[] sp) {
            for (int i = 0; i < bars.length && i < sp.length; i++) bars[i] = sp[i];
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int bw = Math.max(3, w / 32);
            for (int i = 0; i < 32; i++) {
                int bh = (int) (Math.min(1, bars[i] * 1.25) * (h - 8));
                if (bh < 2) continue;
                g2.setColor(grad[i]);
                g2.fillRoundRect(i * bw + 1, h - bh - 3, Math.max(2, bw - 3), bh, 3, 3);
            }
        }
    }
    private static final String MIX_WINDOW_FILE = USER_DIR + "\\mix_window.json";   /* 3.1：混音台窗口状态记忆 */
    private static final String MIX_FX_WINDOW_FILE = USER_DIR + "\\mix_fx_window.json";   /* 4.0.1：效果调音窗状态记忆 */
    private java.io.File[] mixStemFiles = new java.io.File[MIX_N];
    private volatile boolean mixWorking = false;  /* 混音台分离进行中 */
    private static final String MIX_DIR = OUT_ROOT + "\\mix";   /* 混音台各轨缓存 + 作品 + 导出分轨 */
    /* ---- 混音台 2.0：专业调音台（竖推子通道条 + MASTER 主控 + VU 电平表） ---- */
    private VFader mixMasterSlider;               /* MASTER 主音量（3.0：专业渐变推子，0-1 → 0-200%） */
    private JLabel mixMasterLabel;
    private LevelMeter[] mixVus;                   /* 每轨电平表（3.0 组件库：绿黄红分段+峰值线） */
    private LevelMeter mixMasterVuL, mixMasterVuR; /* MASTER 双声道电平表 */
    private JLabel mixBpmLabel;                   /* 顶部 BPM 信息 */
    private JLabel npBpm;                         /* 沉浸式页 BPM 显示 */
    private final java.util.Map<String, Double> bpmCache = new java.util.HashMap<>();  /* 歌曲路径→BPM */
    /* 4.0.1 beta：智能音效（按 BPM 自动切 EQ/效果）+ 空间音频（环绕/混响/杜比档位） */
    private boolean smartFxOn = false;                   /* 智能音效开关（默认关，音效平直） */
    private String smartFxAppliedFor = "";               /* 已自动应用智能音效的歌曲路径（防重复覆盖） */
    /* AI 自动调音（QQ音乐大模型音效路线）：切歌后台分析频谱 → 按低/中/高能量"缺什么补什么"自动匹配预设 */
    private final java.util.Map<String, float[]> aiSpecCache = new java.util.concurrent.ConcurrentHashMap<>();   /* path → 64 段平均频谱 dBFS */
    private final java.util.Map<String, double[]> aiMasterAdvice = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> aiSpecBusy = java.util.concurrent.ConcurrentHashMap.newKeySet();          /* 正在分析的路径（防并发重复） */
    private int spaceMode = 0;                           /* 空间音频档位：0=关 1=虚拟声场 2=环境混响 3=3D环绕 */
    private static final String[] SPACE_NAMES = {"关闭", "虚拟声场", "环境混响", "3D环绕"};
    private RoundedButton smartFxBtn, spaceBtn;        /* 智能音效 / 空间音频按钮 */
    /* 4.1.4 专业混响台参数（跨歌记忆，重启恢复）：0房间 1大厅 2板式 3弹簧 4教堂 */
    private boolean revOn = false;
    private int revMode = 1;
    private int revWetPct = 35;          /* 干湿比（湿声占比）0~100 */
    private int revPreMs = 15;            /* 预延迟 0~80ms */
    private double revDecaySec = 2.4;     /* 衰减时间 0.3~8s */
    private int revDampPct = 30;          /* 高频阻尼 0~100 */
    private static final String[] REV_NAMES = {"房间", "大厅", "板式", "弹簧", "教堂"};
    /* 预设参数：wet% / preMs / decaySec / damp% */
    private static final int[][] REV_PRESETS = {
            {25,  8,  90, 35},   /* 房间：短、干、明亮 */
            {35, 15, 240, 30},   /* 大厅：默认 */
            {30, 10, 180, 20},   /* 板式：明亮平滑 */
            {28,  6, 120, 10},   /* 弹簧：金属感、低阻尼 */
            {45, 25, 450, 40}    /* 教堂：长、湿、吸高频 */
    };
    private final java.util.Map<String, String> keyCache = new java.util.HashMap<>();  /* 歌曲路径→调性（D6 智能歌库） */
    private static final String META_FILE = USER_DIR + "\\music_meta.json";           /* BPM/调性/和弦持久化缓存 */
    private final java.util.Map<String, java.util.List<ComposerPanel.DetectedChord>> chordCache = new java.util.HashMap<>();  /* 歌曲路径→和弦序列（元数据缓存，右键秒开不重跑） */
    private volatile boolean chordWorking = false;   /* 和弦识别防并发 */
    private final java.util.Map<String, MelodyMeta> melodyCache = new java.util.HashMap<>();  /* 歌曲路径→人声旋律元信息（秒开不重跑） */
    private volatile boolean melodyWorking = false;  /* 人声旋律提取防并发 */
    private int bpmFilterMode = 0;   /* 智能分组：0=全部 1=慢速<90 2=中速90-120 3=快速>120 */
    /* ---- KTV 专业功能：演唱录音回放 / 单句循环练唱 / 段落评分明细 ---- */
    private File ktvRecFile;                      /* 本次演唱录音文件（唱完生成，可回放） */
    /* 4.0.1 beta-①：翻唱录音棚（独立窗口 + 作品列表持久化） */
    private StudioDialog studioDlg;               /* 录音棚窗口 */
    private java.util.List<StudioWork> studioWorks = new java.util.ArrayList<>();  /* 作品列表 */
    private static final File STUDIO_LIST_FILE = new File(MIX_DIR + "\\作品\\作品列表.json");
    private volatile boolean ktvPractice;         /* 单句循环练唱中 */
    private java.util.List<String> ktvLineDetail = new java.util.ArrayList<>();   /* 每句明细：歌词|分 */
    private RoundedButton ktvPracticeBtn;         /* ktvBox 练唱按钮 */
    private RoundedButton ktvRecBtn;              /* ktvBox 回放按钮 */
    private RoundedButton ktvExportBtn;           /* ktvBox 导出作品按钮（2.1） */
    private volatile boolean ktvRecPlaying;       /* 录音回放中 */
    private volatile boolean fullscreenOn;        /* 沉浸页全屏中 */
    private JButton npFullBtn;                    /* 沉浸页全屏按钮 */
    private java.awt.Rectangle preFullBounds;     /* 全屏前的窗口位置大小 */
    /* ---- 音频指纹（歌词对齐用） ---- */
    private final java.util.Map<String, double[]> fpCache = new java.util.concurrent.ConcurrentHashMap<>();  /* 路径→指纹向量 */
    private final java.util.Map<String, Double> fpDurCache = new java.util.HashMap<>(); /* 路径→时长 */
    private volatile boolean fpWorking = false;   /* 指纹计算防并发 */
    private volatile Song fpPendingMatch = null;  /* 指纹算完后待匹配的歌 */
    private RoundedButton fpMatchBtn;             /* 歌词面板「声纹匹配」按钮 */
    /* ---- 响度统一（EBU R128，把每首歌音量拉齐） ---- */
    private final java.util.Map<String, Double> loudCache = new java.util.concurrent.ConcurrentHashMap<>();  /* 路径→LUFS */
    private volatile boolean loudnessOn = true;   /* 响度自动补偿开关 */
    private volatile boolean loudWorking = false; /* 测量防并发 */
    private FlatTextButton loudBtn;               /* 响度开关按钮 */
    private FlatTextButton fadeBtn, djBtn;        /* 4.3：淡入淡出 / 自动串烧开关 */
    /* ---- HiFi 比特直通（4.2 大功能1）：旁路全部染色 DSP，原生规格直通；临时试听，重启默认关 ---- */
    private volatile boolean hifiOn = false;
    private final java.util.Map<String, Object> hifiBackup = new java.util.HashMap<>();  /* 直通前音效状态快照，关闭后原样恢复 */
    private RoundedButton hifiBtn;                /* HiFi 直通开关按钮 */
    private JLabel hifiSpecLab;                   /* 当前曲目输出规格标签（格式/采样率/位深/声道/码率） */
    /* ---- 4.2：主界面「码率」列缓存（path → "320k" / "1411k" / "—"），后台自动爬取，切歌单保留 ---- */
    private static final java.util.Map<String, String> bitrateCache = new java.util.concurrent.ConcurrentHashMap<>();
    /* ---- 4.2 实时母带总线：0=关 1=轻 2=中 3=强（C 引擎常驻多段压缩 + 声场加宽 + 软限幅） ---- */
    private volatile int rtMasterLevel = 0;
    private RoundedButton rtMasterBtn;
    private volatile boolean bitrateProbing = false;
    /* ---- 4.2 大功能2：人声打磨链（齿音消除 + 通透激励 + 口水音抑制），附加偏移叠加在十段 EQ 之上 ---- */
    private boolean vcOn = false;                /* 打磨链总开关（默认关） */
    private final int[] vocalChainEQ = new int[10];   /* 打磨链对十段 EQ 的附加偏移，关闭时全 0 */
    private int vcDeEsser = 0;                    /* 齿音消除强度 0~100 */
    private int vcExciter = 0;                   /* 通透激励强度 0~100 */
    private int vcMouth = 0;                      /* 口水音/呼吸音抑制强度 0~100 */
    private RoundedButton vcEntryBtn;            /* 音效台「人声打磨」入口按钮（状态联动） */
    private RoundedButton karaBtn;               /* 纯伴奏按钮（去人声，KTV 跟唱） */
    /* ---- KTV 评分（嵌在大播放页里） ---- */
    private KtvEngine ktvEngine;                 /* 音高检测/麦克风引擎 */
    private boolean micAntiHowl = false;         /* 外放防啸叫模式：返听麦增益钳制在安全值（音箱外放唱歌用） */
    private int howlFrames = 0;                  /* 啸叫特征连续帧计数（单一频点占比高） */
    private javax.swing.Timer antiHowlTimer;     /* 啸叫检测定时器 */
    private JSlider micGainSlider;               /* 麦克风弹窗麦音量滑杆（检测到啸叫时同步显示） */
    private javax.swing.Timer ktvTimer;          /* 评分驱动定时器 */
    private double[] ktvRef;                     /* 参考旋律音高曲线（100ms/帧，0=静音） */
    private volatile double ktvPitch, ktvVol;    /* 麦克风最新一帧 */
    private double ktvScore, ktvTotal;           /* 累计得分/有效帧数 */
    private long ktvLastPos;                     /* 最近播放位置 */
    private boolean ktvActive;                   /* KTV 评分运行中 */
    private boolean guideSwitching = false;      /* 伴唱导唱混音换文件中（防误判切歌） */
    private long guideSwitchStart, guideTargetPos;
    private javax.swing.JPanel ktvBox;           /* 大播放页内嵌 KTV 评分面板 */
    private KtvJumpBar ktvJump;                  /* KTV 音高律动条（一排跳动长方形） */
    private javax.swing.JLabel ktvPitchL, ktvStatusL, ktvGradeL;
    private SpectrumPanel spectrumPanel;   /* 2.0 专业频谱分析器（大播放页） */
    private javax.swing.Timer ktvAutoNext;       /* 唱完 1 分钟自动下一首 */
    private volatile boolean ktvFinishPending;   /* KTV 收尾等待窗口：60 秒内禁止自然播完秒切歌 */
    private volatile boolean transposeBusy;      /* 变调/混音生成中：防止同文件并发生成导致播放失败误切歌 */
    private volatile String currentPlayingPath;  /* 4.0.1：当前正在播放的文件路径（判断是否变调版/恢复原调用） */
    private volatile Integer pendingTranspose;   /* 4.0.1：变调生成中再次点击 → 排队，生成完成后自动应用新变调（防"点了没变"） */
    private volatile long suppressAutoAdvanceUntil;  /* 变调/播放失败后的切歌抑制窗口：此时间前绝不 autoAdvance */
    private javax.swing.Timer ktvCountdown;      /* 分离完 3-2-1 倒计时开唱 */
    private java.util.List<LrcLine> ktvLrc = new java.util.ArrayList<>();
    private int ktvLineIdx = -1;                 /* 逐句评分：当前句索引 */
    private double ktvLineScore, ktvLineTotal;   /* 句内累计 */
    private double ktvLineScorePct;              /* 已定格的本句分（句切换后显示） */
    private javax.swing.JSlider ktvGuide;        /* 伴唱人声滑杆 */
    private javax.swing.JLabel ktvGuideValL;
    private javax.swing.JPanel ktvGuideRowWrap;  /* 伴唱按钮 + 滑杆（点按钮展开，KTV 机风格） */
    private javax.swing.JButton ktvGuideBtn;     /* 伴唱按钮 */
    private javax.swing.Timer ktvGuideTimer;     /* 滑杆防抖混合 */
    private javax.swing.JSlider npVolSlider;     /* 大播放页音量条 */
    private javax.swing.JLabel npVolValL;
    private RoundedButton npGuideBtn, npVolBtn, npTpBtn, npRestartBtn, npMicBtn;  /* 底部伴唱/音量/变调/重唱/麦克风小按钮 */

    /** 底部小按钮弹出竖滑杆：isVolume=true 音量，false 伴唱导唱（KTV 机风格） */
    private void showNpSliderPopup(Component invoker, boolean isVolume, Song s) {
        javax.swing.JPopupMenu pop = new javax.swing.JPopupMenu();
        pop.setOpaque(false);
        pop.setBackground(new Color(0, 0, 0, 0));              /* V4.0.1：容器本身透明，去外层直角壳 */
        pop.setBorder(javax.swing.BorderFactory.createEmptyBorder());
        pop.setLightWeightPopupEnabled(true);                  /* 强制 lightweight，圆角外区域透出主窗 */
        JPanel box = new JPanel(new BorderLayout(4, 6));
        box.setOpaque(false);
        /* V4.0.1：弹窗圆角化 —— 圆角背景 + 圆角描边（与全局圆角体系一致） */
        box.setBorder(javax.swing.BorderFactory.createCompoundBorder(
                new RoundedBgBorder(14, Theme.col(0xCCD4D8, 0x3A445A)),
                javax.swing.BorderFactory.createEmptyBorder(10, 10, 10, 10)));
        box.setBackground(Theme.col(0xF0F4F2, 0x1E2638));   /* RoundedBgBorder 用它画圆角背景 */
        int init = isVolume ? (volumeSlider != null ? volumeSlider.getValue() : 60)
                            : (ktvGuide != null ? ktvGuide.getValue() : 0);
        javax.swing.JSlider sl = new javax.swing.JSlider(SwingConstants.VERTICAL, 0, 100, init);
        sl.setOpaque(false);
        sl.setUI(new RoundSliderUI(sl));   /* V4.0.1：圆角轨道 + 圆形滑块 */
        sl.setPreferredSize(new Dimension(36, 140));
        sl.setMajorTickSpacing(50);
        sl.setMinorTickSpacing(10);
        sl.setPaintTicks(false);
        box.add(sl, BorderLayout.CENTER);
        final JLabel valL = new JLabel(init + "%", SwingConstants.CENTER);
        valL.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        valL.setForeground(new Color(0xFF, 0xD1, 0x66));
        box.add(valL, BorderLayout.SOUTH);
        pop.add(box);
        pop.show(invoker, (invoker.getWidth() - pop.getPreferredSize().width) / 2, -pop.getPreferredSize().height - 8);
        sl.addChangeListener(e -> {
            int v = sl.getValue();
            valL.setText(v + "%");
            if (isVolume) {
                if (AudioEngine.AVAILABLE) AudioEngine.setVolume(v);
                if (volumeSlider != null) volumeSlider.setValue(v);
            } else {
                if (ktvGuide != null) ktvGuide.setValue(v);   /* 触发隐藏滑杆监听 → 防抖导唱混音 */
            }
        });
    }
    private volatile boolean karaMode = false;   /* 正常页纯伴奏（KTV）模式 */
    private volatile boolean ktvMode = false;    /* KTV 是否激活（= 正常页 karaMode 或 大播放页 npKaraOn，两页互不相通） */
    private volatile boolean npKaraOn = false;   /* 大播放页独立 KTV 模式开关 */
    private volatile String karaWavPath = null;
    private volatile boolean karaWorking = false;
    private volatile boolean modeSwitching = false; /* 模式切换中（play后短暂st=0，不算播完） */
    /** 模式切换前保存的播放进度（毫秒），play 新 wav 后 seek 回去实现无缝续播 */
    private long modeResumeMs = -1;
    /* 4.0 全局小5：操作与导出日志（内存环形 200 条 + debug.log 文件双写） */
    private static final java.util.List<String> opLogBuffer = new java.util.ArrayList<>();
    private static final int OP_LOG_MAX = 200;
    private void opLog(String msg) {
        String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date()) + "  " + msg;
        synchronized (opLogBuffer) {
            opLogBuffer.add(line);
            while (opLogBuffer.size() > OP_LOG_MAX) opLogBuffer.remove(0);
        }
        debugLog(msg);
    }
    private static void debugLog(String msg) {
        try {
            /* 4.1：日志写用户数据目录 %APPDATA%\EchoRealm\debug.log（不再写死 D 盘） */
            java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(USER_DIR, "debug.log"), true);
            fw.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()) + " " + msg + "\n");
            fw.close();
        } catch (Exception ignored) {}
    }
    private int currentPreset = 6;            /* 当前预设索引（默认平直） */
    private int currentFxCode = 0;            /* 4.0.3：当前效果模式码（0 关 / 2 环绕 / 4 人声增强 / 5 混响 / 6 杜比 / 7 去伴奏 / 8 黑胶 / 9 磁带 / 10 电子管 / 11 虚拟环绕），音效台效果按钮即时高亮 */

    /** 3.0 收尾：主界面状态栏三色提示（0 普通灰 / 1 警告黄 / 2 错误红） */
    private void setStatus(String msg, int kind) {
        statusLabel.setForeground(kind == 0 ? C_SUB : (kind == 1 ? new java.awt.Color(0xEF, 0xAF, 0x4D) : new java.awt.Color(0xF0, 0x6A, 0x6A)));
        statusLabel.setText(msg);
    }


    /** 音效模式弹出菜单 */
    private void showPresetMenu(java.awt.Component anchor) {
        JPopupMenu menu = new JPopupMenu();
        for (int i = 0; i < EQ_PRESET_NAMES.length; i++) {
            final int preset = i;
            JCheckBoxMenuItem item = new JCheckBoxMenuItem(EQ_PRESET_NAMES[i], i == currentPreset);
            item.addActionListener(e -> applyPreset(preset));
            menu.add(item);
        }
        menu.show(anchor, 0, anchor.getHeight());
    }

    /* 歌词偏移调节：滑杆 -3s ~ +3s，实时应用并保存。
     * 歌词偏快（提前亮）→ 往右调（+）让歌词整体延后；偏慢 → 往左调（-）。 */
    private void showLrcOffsetDialog(java.awt.Component anchor) {
        final JDialog dlg = new JDialog(frame, "歌词偏移", true);
        dlg.setLayout(new BorderLayout(8, 8));
        JPanel body = new JPanel(new BorderLayout(8, 8));
        body.setBorder(new EmptyBorder(12, 14, 8, 14));
        JLabel tip = new JLabel("歌词偏快 → 往右调（+）延后；偏慢 → 往左调（-）提前", SwingConstants.CENTER);
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        tip.setForeground(C_SUB);
        final JSlider sl = new JSlider(-3000, 3000, Math.max(-3000, Math.min(3000, lyricOffsetMs)));
        sl.setPreferredSize(new Dimension(380, 34));
        sl.setMajorTickSpacing(1000);
        sl.setPaintTicks(true);
        sl.setPaintLabels(true);
        final JLabel val = new JLabel(String.format("%+.1f 秒", lyricOffsetMs / 1000.0), SwingConstants.CENTER);
        val.setFont(new Font("Microsoft YaHei", Font.BOLD, 15));
        val.setForeground(C_ACCENT);
        sl.addChangeListener(e -> {
            lyricOffsetMs = sl.getValue();
            val.setText(String.format("%+.1f 秒", sl.getValue() / 1000.0));
            if (lyricOverlay != null && lyricOverlay.isOn()) {
                syncLyrics(AudioEngine.AVAILABLE ? AudioEngine.getPosition() : 0);
            }
        });
        body.add(tip, BorderLayout.NORTH);
        body.add(sl, BorderLayout.CENTER);
        body.add(val, BorderLayout.SOUTH);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 0));
        JButton reset = new JButton("归零");
        reset.addActionListener(e -> sl.setValue(0));
        JButton ok = new JButton("确定");
        ok.addActionListener(e -> { saveState(); dlg.dispose(); });
        btns.add(reset);
        btns.add(ok);
        dlg.add(body, BorderLayout.CENTER);
        dlg.add(btns, BorderLayout.SOUTH);
        dlg.pack();
        dlg.setLocationRelativeTo(anchor);
        dlg.setVisible(true);
    }

    /** 一键应用均衡器预设 */

    /* ---- AI 人声分离（Demucs）：去伴奏留人声 ---- */
    /** 用歌曲路径的 MD5 做 vocals 缓存文件名（与转码 cacheName 一致），避免 hashCode 碰撞和同歌不同路径重复分离 */
    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
    /** 友好文件名：歌手~歌名（Windows 非法字符清洗）；歌名/歌手缺失时用 MD5 前 8 位兜底防重名 */
    private static String sanitizeFileName(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (t.length() > 120) t = t.substring(0, 120);   /* 防超长歌名撞 NTFS 255 上限 */
        return t;
    }
    private static String friendlySongName(Song s) {
        String art = (s.artist == null ? "" : s.artist).trim();
        String tit = (s.title == null ? "" : s.title).trim();
        String name;
        if (!tit.isEmpty()) name = art.isEmpty() ? tit : art + "~" + tit;
        else name = md5Hex(s.path).substring(0, 8);
        return sanitizeFileName(name);
    }
    /** AI 人声分离缓存：人声版/伴奏版/KTV版 前缀 + 歌手~歌名（旧 MD5 命名自动迁移，不重复分离） */
    private static String vocalCacheName(Song s, String suffix) {
        String friendly = friendlySongName(s);
        String prefix;
        if (".wav".equals(suffix)) prefix = "人声版 " + friendly;
        else if (suffix.startsWith("_inst")) prefix = "伴奏版 " + friendly;
        else if (suffix.startsWith("_kara")) prefix = "KTV版 " + friendly;
        else prefix = friendly;
        String nf = VOCAL_DIR + "\\" + prefix + suffix;
        /* 迁移旧 MD5 命名缓存：新文件不存在而旧文件在 → 改名复用 */
        String of = VOCAL_DIR + "\\" + md5Hex(s.path) + suffix;
        if (!new java.io.File(nf).exists() && new java.io.File(of).exists()) {
            try { new java.io.File(of).renameTo(new java.io.File(nf)); } catch (Exception ignored) {}
        }
        return nf;
    }

    private File vocalCacheFile(Song s) {
        return new File(vocalCacheName(s, ".wav"));
    }

    /** 切模式前：记住当前播放进度 */
    private void saveModeResume() {
        try {
            modeResumeMs = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1)
                    ? AudioEngine.getPosition() : -1;
        } catch (Throwable t) { modeResumeMs = -1; }
    }
    /** play() 新音频后：seek 回记住的进度实现无缝续播，用完即清 */
    private void applyModeResume() {
        if (modeResumeMs > 0) {
            try { AudioEngine.seek(modeResumeMs); } catch (Throwable ignored) {}
        }
        modeResumeMs = -1;
    }

    /* 关闭人声/乐器模式后播回原始音频源：
     * wav 直接播原文件；flac/mp3 这类用开模式前已转好的 cache wav（C 引擎只认 16bit wav）。
     * 失败就置 playFailed，避免 30s 超时后被误判「播完」而自动切歌。 */
    private void resumeOriginalTrack(Song s) {
        String origPath = "wav".equalsIgnoreCase(s.format) ? s.path : cacheName(s.path);
        File origFile = new File(origPath);
        if (!origFile.exists()) {
            /* cache 被删等极端情况：走正常起播（内部重新转码），放弃无缝进度 */
            playAt(currentIndex);
            return;
        }
        long saved = (AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
        activeSpeedRate = 1.0;   /* 4.4：回原声即原速 */
        modeSwitching = true;
        modeSwitchStart = System.currentTimeMillis();
        int r = AudioEngine.play(origPath);
        if (r != 0) {
            playFailed = true;
            modeSwitching = false;
            statusLabel.setText("恢复原声失败：" + AudioEngine.errMsg(r));
            return;
        }
        applyVolume();
        AudioEngine.setBalance(balanceSlider.getValue());
        for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
        if (saved > 0) { try { AudioEngine.seek(saved); } catch (Throwable ignored) {} }
    }

    private void toggleVocalMode() {
        debugLog(">>> toggleVocalMode 点击, currentIndex=" + currentIndex + ", vocalMode=" + vocalMode);
        cancelSpeedForMode();   /* 4.4：进分离模式，倍速自动回 1.0× */
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            statusLabel.setText("请先选择一首歌再开启 AI 人声");
            return;
        }
        Song s = songs.get(currentIndex);
        vocalMode = !vocalMode;
        if (vocalMode) {
            instMode = false;
            instWavPath = null;
            karaMode = false;
            npKaraOn = false;
            ktvMode = false;
            karaWavPath = null;
        }
        updateModeButtonColor();
        if (!vocalMode) {
            vocalWavPath = null;
            if (vocalBtn != null) vocalBtn.setText("AI人声");
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                resumeOriginalTrack(s);
            }
            statusLabel.setText("已恢复原声");
            return;
        }
        /* 与人声互斥：开人声自动关伴奏 */
        if (instMode) {
            instMode = false;
            instWavPath = null;
            if (instBtn != null) instBtn.setText("不插电");
        }
        if (vocalBtn != null) vocalBtn.setText("AI人声");
        File v = vocalCacheFile(s);
        if (v.exists()) {
            vocalWavPath = v.getAbsolutePath();
            debugLog("  人声缓存存在: " + v.getAbsolutePath() + ", 大小=" + v.length());
            debugLog("  play前 st=" + AudioEngine.getState());
            saveModeResume();
            modeSwitching = true;
            modeSwitchStart = System.currentTimeMillis();
            AudioEngine.play(v.getAbsolutePath());
            debugLog("  play后 st=" + AudioEngine.getState() + ", pos=" + AudioEngine.getPosition() + ", dur=" + AudioEngine.getDuration());
            applyVolume();
            AudioEngine.setBalance(balanceSlider.getValue());
            for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
            applyModeResume();
            statusLabel.setText("AI 人声版：" + s.display());
        } else {
            startVocalSplit(s);
        }
    }

    /** 4.0.1：混音台 6 轨已分离 → 其 vocals 轨就是 AI 人声轨，复制复用为人声版，不再重复跑 2-stem 分离 */
    private boolean tryReuseMixForVocal(Song s) {
        File stem = mixStemFile(s, "vocals");
        if (!stem.exists()) return false;
        File target = vocalCacheFile(s);
        if (target.exists() && target.length() > 0) return true;
        try {
            target.getParentFile().mkdirs();
            java.nio.file.Files.copy(stem.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return target.exists();
        } catch (Exception e) { return false; }
    }

    /** 4.0.1：混音台 6 轨已分离 → 伴奏版 = vocals 之外 5 轨 ffmpeg amix 混音（人声=vocals，其余全合成伴奏） */
    private boolean tryReuseMixForInst(Song s) {
        if (!mixStemsReady(s)) return false;
        File target = instCacheFile(s);
        if (target.exists() && target.length() > 0) return true;
        String ff = ffmpegPath();
        if (ff == null) return false;
        try {
            target.getParentFile().mkdirs();
            java.util.ArrayList<String> cmd = new java.util.ArrayList<>();
            cmd.add(ff); cmd.add("-y");
            java.util.ArrayList<String> ins = new java.util.ArrayList<>();
            int idx = 0;
            for (String st : MIX_STEMS) {
                if ("vocals".equals(st)) continue;
                File f = mixStemFile(s, st);
                if (!f.exists()) return false;
                cmd.add("-i"); cmd.add(f.getAbsolutePath());
                ins.add("[" + idx + ":a]");
                idx++;
            }
            cmd.add("-filter_complex");
            StringBuilder fc = new StringBuilder();
            for (String in : ins) fc.append(in);
            fc.append("amix=inputs=").append(idx).append(":duration=longest:normalize=0");
            cmd.add(fc.toString());
            cmd.add("-ar"); cmd.add("44100"); cmd.add("-ac"); cmd.add("2");
            cmd.add(target.getAbsolutePath());
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            readAll(p.getInputStream());
            return p.waitFor() == 0 && target.exists();
        } catch (Exception e) { return false; }
    }

    /** 4.0.1：人声分离成功后的统一处理（真实分离完成 or 复用混音台 vocals 轨都走这里） */
    private void onVocalSplitReady(final Song s) {
        Song pb = pendingBothTranscribe;
        if (pb != null) { pendingBothTranscribe = null; startChordMelody(pb); }
        Song pm = pendingMelodyExtract;
        if (pm != null) { pendingMelodyExtract = null; startMelodyExtract(pm); }
        if (vocalMode && currentIndex >= 0 && currentIndex < songs.size()
                && songs.get(currentIndex).path.equals(s.path)) {
            vocalWavPath = vocalCacheFile(s).getAbsolutePath();
            statusLabel.setText("人声分离完成，播放 AI 人声版：" + s.display());
            if (AudioEngine.AVAILABLE) {
                long resume = (AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
                modeSwitching = true;
                modeSwitchStart = System.currentTimeMillis();
                if (AudioEngine.play(vocalCacheFile(s).getAbsolutePath()) != 0) { playFailed = true; modeSwitching = false; }
                else seekAfterPlay(resume);
            }
        } else {
            if (ktvMode && currentIndex >= 0 && currentIndex < songs.size()
                    && songs.get(currentIndex).path.equals(s.path)) {
                statusLabel.setText("人声就绪，开始 KTV 评分：" + s.display());
                openKtvWindow(s);
            } else {
                statusLabel.setText("人声分离完成（已缓存）");
            }
        }
        if (pipelineStep == 3 && pipelineSong != null) {
            statusLabel.setText("全分离完成：伴奏 / 乐器 / 人声 三个版本均已就绪，点对应按钮即可试听");
            pipelineStep = 0;
            pipelineSong = null;
        }
        queueNextSplitIfNeeded();
    }

    /** 4.0.1：伴奏分离成功后的统一处理（真实分离完成 or 复用混音台 5 轨混音都走这里） */
    private void onInstSplitReady(final Song s) {
        if (instMode && currentIndex >= 0 && currentIndex < songs.size()
                && songs.get(currentIndex).path.equals(s.path)) {
            instWavPath = instCacheFile(s).getAbsolutePath();
            statusLabel.setText("分离完成，播放 人声+乐器 版：" + s.display());
            if (AudioEngine.AVAILABLE) {
                long resume = (AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
                modeSwitching = true;
                modeSwitchStart = System.currentTimeMillis();
                if (AudioEngine.play(instCacheFile(s).getAbsolutePath()) != 0) { playFailed = true; modeSwitching = false; }
                else seekAfterPlay(resume);
            }
        } else {
            statusLabel.setText("伴奏分离完成（已缓存）");
        }
    }

    private void startVocalSplit(Song s) {
        if (vocalWorking || splitBusy) { if (splitBusy) statusLabel.setText("已有分离任务进行中，请稍候…"); return; }
        /* 4.0.1：混音台 6 轨已分离 → 直接复用 vocals 轨，不用再跑一遍人声分离 */
        if (tryReuseMixForVocal(s)) {
            statusLabel.setText("已复用混音台人声轨（人声版就绪）");
            onVocalSplitReady(s);
            return;
        }
        vocalWorking = true;
        splitBusy = true;
        final String out = vocalCacheFile(s).getAbsolutePath();
        statusLabel.setText("AI 人声分离中（首次约 2-5 分钟，模型只下载一次）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(VOCAL_DIR).mkdirs();
                    Process p = new ProcessBuilder(PYTHON, VOCAL_SPLITTER,
                            "--in", s.path, "--out", out, "--ffmpeg", FFMPEG)
                            .redirectErrorStream(true).start();
                    drainWithProgress(p);
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                modeSwitching = true;
                modeSwitchStart = System.currentTimeMillis();
                vocalWorking = false;
                splitBusy = false;
                try {
                    int code = get();
                    if (code == 0 && new File(out).exists()) {
                        onVocalSplitReady(s);   /* 4.0.1：统一成功处理（流水线/播放/KTV/队列） */
                    } else {
                        statusLabel.setText("人声分离失败，已保持原声");
                        vocalMode = false;
                        if (vocalBtn != null) vocalBtn.setText("AI人声");
                    }
                } catch (Exception e) {
                    statusLabel.setText("人声分离异常");
                    vocalMode = false;
                    if (vocalBtn != null) vocalBtn.setText("AI人声");
                }
            }
        }.execute();
    }

    private void maybeAutoVocal(Song s) {
        if (!vocalMode || s == null) return;
        File v = vocalCacheFile(s);
        if (v.exists()) {
            vocalWavPath = v.getAbsolutePath();
            statusLabel.setText("正在播放 AI 人声版：" + s.display());
            if (AudioEngine.AVAILABLE) AudioEngine.play(v.getAbsolutePath());
        } else {
            startVocalSplit(s);
            statusLabel.setText("正在播放：" + s.display() + "（AI人声分离中…）");
        }
    }

    /* ==================== 人声/伴奏平衡推子（0=纯伴奏 50=平衡原声 100=纯人声） ==================== */
    /** 档位文字：纯伴奏 / 平衡 / 纯人声 / 偏伴奏 / 偏人声 */
    private static String mixStatus(int b) {
        if (b <= 5) return "纯伴奏";
        if (b >= 95) return "纯人声";
        if (b == 50) return "平衡原声";
        return b < 50 ? "偏伴奏 " + (100 - b) + "%" : "偏人声 " + b + "%";
    }
    /** 混音缓存档位：1~9 档，避免每个百分比都生成文件 */
    private static int mixSlot(int b) {
        return Math.max(1, Math.min(9, b / 10));
    }

    /** 切歌/滑杆应用入口：平衡档播原声；0/100 直接播分离轨；中间比例生成混音；缺缓存则不打扰 */
    private void maybeAutoVocalBoost(Song s) {
        if (s == null) return;
        if (ktvTranspose != 0) return;                 /* 变调优先：变调开启时不叠加混音 */
        if (vocalMode || instMode || karaMode) return;  /* 分离模式优先：AI人声/不插电/KTV 播的是分离轨，不叠加 */
        if (vocalBoostPct == 50) return;               /* 平衡档就是原声，不处理 */
        File vocal = vocalCacheFile(s), inst = instCacheFile(s);
        if (!vocal.exists() || !inst.exists()) return;  /* 没分离过 → 播原曲，不打扰 */
        boostEqTakeover();                              /* 联动：EQ 人声类预设自动复位，防叠加怼脸 */
        if (vocalBoostPct == 0) { playGeneratedMix(inst, -1, "纯伴奏（KTV 跟唱）", playGen); return; }
        if (vocalBoostPct == 100) { playGeneratedMix(vocal, -1, "纯人声版", playGen); return; }
        int q = mixSlot(vocalBoostPct);
        File out = new File(CACHE_DIR + "\\vocal_mix_" + md5Hex(s.path) + "_" + q + ".wav");
        if (out.exists()) { playGeneratedMix(out, -1, mixStatus(vocalBoostPct), playGen); return; }
        buildVocalMix(s, vocalBoostPct, -1);   /* 切歌场景：从头播 */
    }

    /** 滑杆应用：50 恢复原声；0/100 直接播分离轨；中间比例生成混音并续播 */
    private void applyVocalBoost(final int v) {
        vocalBoostPct = Math.max(0, Math.min(100, v));
        saveState();
        Song cur = currentSongOrNull();
        if (cur == null) { statusLabel.setText("请先播放一首歌再调人声伴奏平衡"); return; }
        if (ktvTranspose != 0) { statusLabel.setText("变调开启时暂不叠加混音（已记住位置，关变调后自动生效）"); return; }
        if (vocalMode || instMode || karaMode) { statusLabel.setText("先退出 AI人声/不插电/KTV 模式再调平衡"); return; }
        long keepPos = AudioEngine.AVAILABLE ? AudioEngine.getPosition() : -1;   /* 记住当前进度，生成后续播，不跳回开头 */
        if (vocalBoostPct == 50) {
            resumeOriginalTrack(cur);
            statusLabel.setText("恢复平衡原声");
            return;
        }
        File vocal = vocalCacheFile(cur), inst = instCacheFile(cur);
        if (!vocal.exists() || !inst.exists()) {
            statusLabel.setText("该歌需先 AI 分离（AI人声+不插电各跑一次）才能调节平衡");
            return;
        }
        boostEqTakeover();
        if (vocalBoostPct == 0) { playGeneratedMix(inst, keepPos, "纯伴奏（KTV 跟唱）", playGen); return; }
        if (vocalBoostPct == 100) { playGeneratedMix(vocal, keepPos, "纯人声版", playGen); return; }
        buildVocalMix(cur, vocalBoostPct, keepPos);
    }

    /** 生成比例混音 wav：人声音量=pct/100、伴奏音量=(100-pct)/100，此消彼长，限幅防削波；带切歌/代次双守卫；seekMs=-1 从头播，>0 续播到指定位置 */
    private void buildVocalMix(final Song s, final int pct, final long seekMs) {
        final int gen = playGen, bgen = ++vocalBoostGen;
        final int q = mixSlot(pct);
        final File out = new File(CACHE_DIR + "\\vocal_mix_" + md5Hex(s.path) + "_" + q + ".wav");
        final File vocal = vocalCacheFile(s), inst = instCacheFile(s);
        if (!vocal.exists() || !inst.exists()) return;
        if (out.exists()) { playGeneratedMix(out, seekMs, mixStatus(pct), gen); return; }
        final String ff = ffmpegPath();
        if (ff == null) { statusLabel.setText("ffmpeg 不可用，无法生成混音"); return; }
        final double gv = pct / 100.0;           /* 人声比例 0~1 */
        final double gi = (100 - pct) / 100.0;   /* 伴奏比例 1~0，此消彼长 */
        statusLabel.setText("正在生成混音（" + mixStatus(pct) + "）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(CACHE_DIR).mkdirs();
                    ProcessBuilder pb = new ProcessBuilder(ff, "-y",
                            "-i", vocal.getAbsolutePath(), "-i", inst.getAbsolutePath(),
                            "-filter_complex", String.format("[0:a]volume=%f[v];[1:a]volume=%f[i];[v][i]amix=inputs=2:duration=longest:normalize=0,alimiter=limit=0.95[out]", gv, gi),
                            "-map", "[out]", "-ar", "44100", "-ac", "2", "-sample_fmt", "s16", out.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    byte[] tmp = new byte[8192];
                    java.io.InputStream is = p.getInputStream();
                    int n;
                    while ((n = is.read(tmp)) > 0) { }
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                try {
                    if (gen != playGen || bgen != vocalBoostGen) return;   /* 已切歌/滑杆又动了：丢弃过期结果 */
                    if (get() == 0 && out.exists()) {
                        playGeneratedMix(out, seekMs, mixStatus(pct), gen);
                    } else {
                        statusLabel.setText("混音生成失败，保持当前播放");
                        opLog("平衡混音失败：" + s.display() + " pct=" + pct);
                    }
                } catch (Exception ignored) {}
            }
        }.execute();
    }

    /** 联动：增强生效时把 EQ 的"人声/人声清晰"预设复位为平直，防双重叠加怼脸 */
    private void boostEqTakeover() {
        if (currentPreset == 0 || currentPreset == 12) {
            applyPreset(6);   /* 平直 */
            statusLabel.setText("人声/伴奏平衡已接管混音，EQ 人声预设已复位（可重新选择其他预设）");
        }
    }

    /* ---- 乐器模式（人声+旋律乐器，去掉鼓和贝斯） ---- */
    private File instCacheFile(Song s) {
        return new File(vocalCacheName(s, "_inst.wav"));
    }

    private void toggleInstrumentalMode() {
        cancelSpeedForMode();   /* 4.4：进分离模式，倍速自动回 1.0× */
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            statusLabel.setText("请先选择一首歌再开启乐器模式");
            return;
        }
        Song s = songs.get(currentIndex);
        /* 记录当前播放位置，切换后无缝续播 */
        instMode = !instMode;
        if (instMode) {
            vocalMode = false;
            vocalWavPath = null;
            karaMode = false;
            npKaraOn = false;
            ktvMode = false;
            karaWavPath = null;
        }
        updateModeButtonColor();
        if (!instMode) {
            instWavPath = null;
            if (instBtn != null) instBtn.setText("不插电");
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                resumeOriginalTrack(s);
            }
            statusLabel.setText("已恢复原声");
            return;
        }
        /* 互斥：开伴奏自动关人声 */
        if (vocalMode) {
            vocalMode = false;
            vocalWavPath = null;
            if (vocalBtn != null) vocalBtn.setText("AI人声");
        }
        if (instBtn != null) instBtn.setText("不插电");
        File v = instCacheFile(s);
        if (v.exists()) {
            instWavPath = v.getAbsolutePath();
            saveModeResume();
            modeSwitching = true;
            modeSwitchStart = System.currentTimeMillis();
            AudioEngine.play(v.getAbsolutePath());
            applyVolume();
            AudioEngine.setBalance(balanceSlider.getValue());
            for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
            applyModeResume();
            statusLabel.setText("人声+乐器版（无缝切换）：" + s.display());
        } else {
            startInstrumentalSplit(s);
        }
    }

    private void startInstrumentalSplit(Song s) {
        if (instWorking || splitBusy) { if (splitBusy) statusLabel.setText("已有分离任务进行中，请稍候…"); return; }
        /* 4.0.1：混音台 6 轨已分离 → 伴奏版 = vocals 之外 5 轨混音，不用再跑一遍分离 */
        if (tryReuseMixForInst(s)) {
            statusLabel.setText("已复用混音台伴奏轨（伴奏版就绪）");
            onInstSplitReady(s);
            return;
        }
        instWorking = true;
        splitBusy = true;
        final String out = instCacheFile(s).getAbsolutePath();
        statusLabel.setText("AI 人声+乐器分离中（首次约 2-5 分钟，模型只下载一次）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(VOCAL_DIR).mkdirs();
                    Process p = new ProcessBuilder(PYTHON, VOCAL_SPLITTER,
                            "--in", s.path, "--out", out, "--mode", "vocallite", "--ffmpeg", FFMPEG)
                            .redirectErrorStream(true).start();
                    drainWithProgress(p);
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                modeSwitching = true;
                modeSwitchStart = System.currentTimeMillis();
                instWorking = false;
                splitBusy = false;
                try {
                    int code = get();
                    if (code == 0 && new File(out).exists()) {
                        onInstSplitReady(s);   /* 4.0.1：统一成功处理 */
                    } else {
                        statusLabel.setText("人声+乐器分离失败，已保持原声");
                        instMode = false;
                        if (instBtn != null) instBtn.setText("不插电");
                    }
                } catch (Exception e) {
                    statusLabel.setText("人声+乐器分离异常");
                    instMode = false;
                    if (instBtn != null) instBtn.setText("不插电");
                }
                /* 全分离流水线：乐器完成，自动接着分离人声 */
                if (pipelineStep == 2 && pipelineSong != null) {
                    try {
                        if (get() == 0 && instCacheFile(pipelineSong).exists()) {
                            pipelineStep = 3;
                            statusLabel.setText("乐器版就绪，接着分离人声版…");
                            startVocalSplit(pipelineSong);
                        } else { pipelineStep = 0; pipelineSong = null; }
                    } catch (Exception ignored) {}
                }
                queueNextSplitIfNeeded();
            }
        }.execute();
    }

    private void maybeAutoInstrumental(Song s) {
        if (!instMode || s == null) return;
        File v = instCacheFile(s);
        if (v.exists()) {
            instWavPath = v.getAbsolutePath();
            statusLabel.setText("正在播放 人声+乐器 版：" + s.display());
            if (AudioEngine.AVAILABLE) AudioEngine.play(v.getAbsolutePath());
        } else {
            startInstrumentalSplit(s);
            statusLabel.setText("正在播放：" + s.display() + "（人声+乐器未分离，正在处理…）");
        }
    }

    /* ---- 纯伴奏（去人声，留鼓+贝斯+乐器，KTV 跟唱用） ---- */
    private File karaCacheFile(Song s) {
        return new File(vocalCacheName(s, "_kara.wav"));
    }

    /* ==================== KTV 评分系统 ==================== */

    /** 确保处于大播放页（KTV 评分内嵌在大播放页） */
    private void ensureImmersive() {
        if (!immersive) toggleImmersive();
    }

    /** 开 KTV 评分：进大播放页亮评分面板，后台分析原唱旋律做参考，同时开麦 */
    private void openKtvWindow(Song s) {
        closeKtv();
        ktvScore = 0; ktvTotal = 0; ktvPitch = 0; ktvVol = -90; ktvLastPos = 0;
        ktvLineIdx = -1; ktvLineScore = 0; ktvLineTotal = 0; ktvLineScorePct = 0;
        ktvLrc.clear();
        File lrc = lrcFileFor(s.path);
        if (lrc != null && lrc.exists()) ktvLrc = parseLrc(lrc);
        ensureImmersive();
        if (ktvBox != null) {
            ktvBox.setVisible(true);
            if (ktvJump != null) ktvJump.setPitch(-1, -1, 0);
            ktvGradeL.setText(" ");
            ktvPitchL.setText(" ");
            ktvStatusL.setText("正在分析原唱旋律…");
            if (ktvGuide != null) ktvGuide.setValue(0);
            if (ktvGuideValL != null) ktvGuideValL.setText("0%");
            if (ktvGuideBtn != null) ktvGuideBtn.setText("伴唱 0%");
        }
        ktvActive = true;
        /* 参考旋律：优先用已分离人声轨（纯人声最准），否则用转码缓存/原曲（检测已限 80-1500Hz 人声频带） */
        final String refPath;
        File vc = vocalCacheFile(s);
        if (vc != null && vc.exists()) refPath = vc.getAbsolutePath();
        else refPath = ("wav".equalsIgnoreCase(s.format)) ? s.path : cacheName(s.path);
        new SwingWorker<double[], Void>() {
            @Override protected double[] doInBackground() {
                return KtvEngine.analyzeReference(refPath, (int) (s.duration * 10 + 20));
            }
            @Override protected void done() {
                try { ktvRef = get(); } catch (Exception ignored) { ktvRef = null; }
                ktvRefBase = (ktvRef == null) ? null : ktvRef.clone();   /* 存原始参考，供变调平移 */
                if (ktvRef == null || ktvRef.length == 0) {
                    if (ktvStatusL != null) ktvStatusL.setText("没有原唱参考（无法评音高），降级为节奏+音量评分");
                } else {
                    if (ktvStatusL != null) ktvStatusL.setText("参考就绪，跟着伴奏唱吧！");
                }
            }
        }.execute();
        if (ktvEngine == null) ktvEngine = new KtvEngine();
        boolean micOk = ktvEngine.startMic((ms, pitch, vol) -> { ktvPitch = pitch; ktvVol = vol; });
        if (micOk) {
            ktvEngine.startRecording();            /* 唱的同时录下你的声音，唱完可回放 */
        }
        ktvRecFile = null;
        ktvPractice = false;
        ktvLineDetail = new java.util.ArrayList<>();
        if (ktvPracticeBtn != null) ktvPracticeBtn.setText("练唱");
        if (ktvRecBtn != null) { ktvRecBtn.setEnabled(false); ktvRecBtn.setText("回放"); }
        if (ktvExportBtn != null) ktvExportBtn.setEnabled(false);
        if (!micOk && ktvStatusL != null) ktvStatusL.setText("麦克风不可用（只能听伴奏，无评分）");
        if (ktvTimer != null) { ktvTimer.stop(); ktvTimer = null; }
        ktvTimer = new javax.swing.Timer(100, e -> ktvTick(s));
        ktvTimer.start();
    }

    /** 关 KTV 评分（停麦停计时藏面板，伴奏照播） */
    private void closeKtv() {
        ktvActive = false;
        ktvFinishPending = false;
        ktvPractice = false;
        if (ktvAutoNext != null) ktvAutoNext.stop();
        if (ktvCountdown != null) { ktvCountdown.stop(); ktvCountdown = null; }
        if (ktvTimer != null) { ktvTimer.stop(); ktvTimer = null; }
        if (ktvGuideTimer != null) { ktvGuideTimer.stop(); ktvGuideTimer = null; }
        if (ktvEngine != null) { ktvEngine.stopRecording(); ktvEngine.stopMic(); }
        if (ktvBox != null) ktvBox.setVisible(false);
    }

    /** 单句循环练唱开关：到句尾自动跳回句头反复练，再点退出 */
    private void toggleKtvPractice() {
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        ktvPractice = !ktvPractice;
        if (ktvPracticeBtn != null) {
            ktvPracticeBtn.setText(ktvPractice ? "退出练唱" : "练唱");
            ktvPracticeBtn.setBackground(ktvPractice ? Theme.col(0xFFD166, 0xFFD166) : C_PANEL2);
        }
        if (ktvStatusL != null) {
            if (ktvPractice) {
                ktvStatusL.setText("练唱中：单句循环（到句尾自动跳回）");
                if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                    /* 跳到当前歌词句头开始练 */
                    long pos = AudioEngine.getPosition();
                    int li = -1;
                    for (int i = 0; i < ktvLrc.size(); i++) {
                        if (ktvLrc.get(i).timeMs <= pos + 60) li = i; else break;
                    }
                    if (li >= 0) AudioEngine.seek(Math.max(0, ktvLrc.get(li).timeMs - 60));
                }
            } else {
                ktvStatusL.setText("已退出练唱");
            }
        }
    }

    /** 演唱录音回放：唱完点「回放」听自己这一遍，再点停止 */
    private void toggleKtvPlayback() {
        if (ktvRecFile == null || !ktvRecFile.exists()) {
            if (ktvStatusL != null) ktvStatusL.setText("没有录音，唱完一遍再回放");
            return;
        }
        if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1 && ktvRecPlaying) {
            AudioEngine.stop();
            ktvRecPlaying = false;
            if (ktvRecBtn != null) ktvRecBtn.setText("回放");
            return;
        }
        if (!AudioEngine.AVAILABLE) return;
        ktvRecPlaying = true;
        if (ktvRecBtn != null) ktvRecBtn.setText("停止");
        modeSwitching = true; modeSwitchStart = System.currentTimeMillis();   /* 播放录音期间不触发切歌 */
        if (AudioEngine.play(ktvRecFile.getAbsolutePath()) != 0) {
            ktvRecPlaying = false;
            if (ktvRecBtn != null) ktvRecBtn.setText("回放");
        }
        if (ktvStatusL != null) ktvStatusL.setText("回放演唱录音中…（再点「停止」退出）");
    }

    /** KTV 的 3-2-1 倒计时：分离完从 00:00 播，数完才开评分（人声没分好就自动接着分） */
    private void startKtvCountdown(final Song s) {
        if (ktvCountdown != null) { ktvCountdown.stop(); ktvCountdown = null; }
        if (ktvBox != null) {
            ktvBox.setVisible(true);
            if (ktvJump != null) ktvJump.setPitch(-1, -1, 0);
            if (ktvGradeL != null) {
                ktvGradeL.setFont(new Font("Microsoft YaHei", Font.BOLD, 30));
                ktvGradeL.setText("3");
            }
            if (ktvPitchL != null) ktvPitchL.setText(" ");
            if (ktvStatusL != null) ktvStatusL.setText("纯伴奏分离完成，准备开唱！");
        }
        final int[] n = {3};
        ktvCountdown = new javax.swing.Timer(1000, ev -> {
            n[0]--;
            if (n[0] > 0) {
                if (ktvGradeL != null) ktvGradeL.setText(String.valueOf(n[0]));
            } else {
                if (ktvCountdown != null) ktvCountdown.stop();
                ktvCountdown = null;
                maybeOpenKtv(s);   /* 人声就绪直接开评分；没分离好则亮面板接着分离 */
            }
        });
        ktvCountdown.setRepeats(true);
        ktvCountdown.start();
    }

    /** 换文件播之后，过一会儿再试 seek 回原位（刚 play 完内核没就绪，立刻 seek 会被吞） */
    private void seekAfterPlay(final long resume) {
        if (resume <= 0) return;
        final javax.swing.Timer retry = new javax.swing.Timer(150, null);
        retry.addActionListener(ev -> {
            try {
                if (!AudioEngine.AVAILABLE || AudioEngine.getState() != 1) return;
                long cur = AudioEngine.getPosition();
                if (Math.abs(cur - resume) < 400) { retry.stop(); return; }
                AudioEngine.seek(resume);
                if (Math.abs(AudioEngine.getPosition() - resume) < 400) retry.stop();
            } catch (Throwable ignored) {}
        });
        retry.setRepeats(true);
        retry.start();
    }

    /** 把演唱 PCM 写成 WAV 文件（44100 16bit mono），返回文件（失败 null） */
    private File writeKtvWav(byte[] pcm) {
        try {
            File dir = new File(VOCAL_DIR);
            if (!dir.exists()) dir.mkdirs();
            File f = new File(VOCAL_DIR + "\\ktv_rec_" + System.currentTimeMillis() + ".wav");
            java.io.DataOutputStream dos = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(new java.io.FileOutputStream(f)));
            int sr = 44100, ch = 1, bits = 16, dataLen = pcm.length;
            dos.writeBytes("RIFF");
            dos.writeInt(Integer.reverseBytes(36 + dataLen));
            dos.writeBytes("WAVE");
            dos.writeBytes("fmt ");
            dos.writeInt(Integer.reverseBytes(16));
            dos.writeShort(Short.reverseBytes((short) 1));
            dos.writeShort(Short.reverseBytes((short) ch));
            dos.writeInt(Integer.reverseBytes(sr));
            dos.writeInt(Integer.reverseBytes(sr * ch * bits / 8));
            dos.writeShort(Short.reverseBytes((short) (ch * bits / 8)));
            dos.writeShort(Short.reverseBytes((short) bits));
            dos.writeBytes("data");
            dos.writeInt(Integer.reverseBytes(dataLen));
            dos.write(pcm);
            dos.close();
            return f;
        } catch (Exception e) { return null; }
    }

    /** 2.1 功能①：把这一遍演唱导出成作品 —— 人声录音 + 伴奏混音，输出立体声 WAV 到 mix\作品 */
    private void exportKtvWork() {        if (ktvRecFile == null || !ktvRecFile.exists()) {
            if (ktvStatusL != null) ktvStatusL.setText("还没有录音，唱完一遍再导出");
            return;
        }
        File accomp = (karaWavPath != null && new File(karaWavPath).exists()) ? new File(karaWavPath) : null;
        if (accomp == null) {
            if (ktvStatusL != null) ktvStatusL.setText("没有伴奏缓存，无法导出（先分离人声）");
            return;
        }
        try {
            float[][] mix = mixKtvPcm(accomp, ktvRecFile);
            if (mix == null) throw new Exception("混音失败");
            File dir = new File(MIX_DIR + "\\作品");
            if (!dir.exists()) dir.mkdirs();
            Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
            String title = (cs != null ? cs.display() : "演唱作品");
            File out = new File(dir, safeFileName(title) + "_作品.wav");
            writeStereoWav(out, mix[0], mix[1]);
            if (ktvStatusL != null) ktvStatusL.setText("作品已导出：" + out.getAbsolutePath());
        } catch (Exception e) {
            if (ktvStatusL != null) ktvStatusL.setText("导出失败：" + e.getMessage());
        }
    }

    /* ==================== 4.0.1 beta-①：翻唱录音棚 ==================== */

    /** 打开翻唱录音棚窗口（作品列表首次载入） */
    private void openStudioDialog() {
        if (studioDlg == null) studioDlg = new StudioDialog(frame);
        if (studioWorks.isEmpty()) loadStudioWorks();
        studioDlg.refreshWorks();
        studioDlg.refreshCurrent();
        studioDlg.setVisible(true);
    }

    /** 作品列表 → 作品列表.json */
    private void saveStudioWorks() {
        try {
            File dir = STUDIO_LIST_FILE.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (StudioWork w : studioWorks) {
                com.google.gson.JsonObject o = new com.google.gson.JsonObject();
                o.addProperty("title", w.title);
                o.addProperty("score", w.score);
                o.addProperty("time", w.time);
                o.addProperty("file", w.file);
                o.addProperty("type", w.type);
                arr.add(o);
            }
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            root.add("works", arr);
            java.nio.file.Files.write(STUDIO_LIST_FILE.toPath(),
                    new com.google.gson.Gson().toJson(root).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    /** 作品列表.json → 内存（启动/首次打开） */
    private void loadStudioWorks() {
        try {
            if (!STUDIO_LIST_FILE.exists()) return;
            String json = new String(java.nio.file.Files.readAllBytes(STUDIO_LIST_FILE.toPath()), StandardCharsets.UTF_8);
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            com.google.gson.JsonArray arr = root.getAsJsonArray("works");
            studioWorks = new java.util.ArrayList<>();
            for (com.google.gson.JsonElement el : arr) {
                com.google.gson.JsonObject o = el.getAsJsonObject();
                StudioWork w = new StudioWork();
                w.title = o.has("title") ? o.get("title").getAsString() : "演唱作品";
                w.score = o.has("score") ? o.get("score").getAsDouble() : 0;
                w.time = o.has("time") ? o.get("time").getAsString() : "";
                w.file = o.has("file") ? o.get("file").getAsString() : "";
                w.type = o.has("type") ? o.get("type").getAsInt() : 0;
                studioWorks.add(w);
            }
        } catch (Exception ignored) {}
    }

    /** 当前选中歌曲（无则 null） */
    private Song currentSongOrNull() {
        return (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
    }

    /** 混音：伴奏（任意格式→44100/16/2）+ 人声（44100/16/1）→ 左右声道 float[]（伴奏 0.85 / 人声 0.95） */
    private float[][] mixKtvPcm(File accomp, File mic) throws Exception {        javax.sound.sampled.AudioInputStream ais = javax.sound.sampled.AudioSystem.getAudioInputStream(accomp);
        javax.sound.sampled.AudioFormat base = ais.getFormat();
        javax.sound.sampled.AudioFormat target = new javax.sound.sampled.AudioFormat(44100f, 16, 2, true, false);
        javax.sound.sampled.AudioInputStream conv = javax.sound.sampled.AudioSystem.getAudioInputStream(target, ais);
        byte[] ab = readAllStream(conv);
        int af = ab.length / 4;   /* 16bit stereo interleaved */
        javax.sound.sampled.AudioInputStream mis = javax.sound.sampled.AudioSystem.getAudioInputStream(mic);
        javax.sound.sampled.AudioFormat mfmt = mis.getFormat();
        javax.sound.sampled.AudioFormat mt = new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false);
        javax.sound.sampled.AudioInputStream mconv = javax.sound.sampled.AudioSystem.getAudioInputStream(mt, mis);
        byte[] mb = readAllStream(mconv);
        int mf = mb.length / 2;   /* 16bit mono */
        int frames = Math.max(af, mf);
        float[] L = new float[frames], R = new float[frames];
        for (int i = 0; i < af; i++) {
            int idx = i * 4;
            short l = (short) ((ab[idx] & 0xFF) | (ab[idx + 1] << 8));
            short r = (short) ((ab[idx + 2] & 0xFF) | (ab[idx + 3] << 8));
            L[i] = l / 32768f * 0.85f;
            R[i] = r / 32768f * 0.85f;
        }
        for (int i = 0; i < mf && i < frames; i++) {
            int idx = i * 2;
            short m = (short) ((mb[idx] & 0xFF) | (mb[idx + 1] << 8));
            float mv = m / 32768f * 0.95f;
            L[i] = clampF(L[i] + mv);
            R[i] = clampF(R[i] + mv);
        }
        return new float[][]{L, R};
    }

    private static byte[] readAllStream(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        return bos.toByteArray();
    }

    private static float clampF(float v) { return v > 1f ? 1f : (v < -1f ? -1f : v); }

    /** 写 44100/16bit/立体声 WAV */
    private void writeStereoWav(File f, float[] L, float[] R) throws java.io.IOException {
        int frames = Math.min(L.length, R.length);
        java.io.DataOutputStream dos = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(f)));
        int dataLen = frames * 4;
        dos.writeBytes("RIFF");
        dos.writeInt(Integer.reverseBytes(36 + dataLen));
        dos.writeBytes("WAVE");
        dos.writeBytes("fmt ");
        dos.writeInt(Integer.reverseBytes(16));
        dos.writeShort(Short.reverseBytes((short) 1));
        dos.writeShort(Short.reverseBytes((short) 2));
        dos.writeInt(Integer.reverseBytes(44100));
        dos.writeInt(Integer.reverseBytes(44100 * 2 * 2));
        dos.writeShort(Short.reverseBytes((short) 4));
        dos.writeShort(Short.reverseBytes((short) 16));
        dos.writeBytes("data");
        dos.writeInt(Integer.reverseBytes(dataLen));
        byte[] out = new byte[frames * 4];
        for (int i = 0; i < frames; i++) {
            int idx = i * 4;
            short l = (short) (clampF(L[i]) * 32767f);
            short r = (short) (clampF(R[i]) * 32767f);
            out[idx] = (byte) (l & 0xFF);
            out[idx + 1] = (byte) ((l >> 8) & 0xFF);
            out[idx + 2] = (byte) (r & 0xFF);
            out[idx + 3] = (byte) ((r >> 8) & 0xFF);
        }
        dos.write(out);
        dos.close();
    }

    /** KTV 收尾：定住大字总分，1 分钟后自动下一首（播到尾巴或自然放完都走这，保证大分能出） */
    private void finishKtv(double pct) {
        pct = Math.max(0, Math.min(100, pct));
        ktvFinishPending = true;   /* 收尾等待窗口：60 秒内禁止 tick 的自然播完秒切歌 */
        if (ktvJump != null) ktvJump.setPitch(-1, ktvPitch, pct, ktvVol);
        if (ktvGradeL != null) {
            ktvGradeL.setText("总分：" + String.format("%.0f", pct) + "（" + KtvEngine.grade(pct) + "）");
            ktvGradeL.setForeground(pct >= 80 ? new Color(0x5C, 0xE0, 0xB0) : pct >= 60 ? new Color(0xFF, 0xD1, 0x66) : new Color(0xFF, 0x6B, 0x6B));
        }
        if (ktvStatusL != null) ktvStatusL.setText("唱完啦！1 分钟后自动下一首（也可点「下一曲」）");
        ktvActive = false;
        if (ktvTimer != null) ktvTimer.stop();
        /* 保存演唱录音：唱完这一遍存下来，点「回放」能听自己唱的 */
        if (ktvEngine != null) {
            byte[] pcm = ktvEngine.stopRecording();
            if (pcm != null && pcm.length > 0) ktvRecFile = writeKtvWav(pcm);
        }
        if (ktvRecBtn != null && ktvRecFile != null) { ktvRecBtn.setEnabled(true); ktvRecBtn.setText("回放"); }
        if (ktvExportBtn != null && ktvRecFile != null) ktvExportBtn.setEnabled(true);
        if (ktvEngine != null) ktvEngine.stopMic();
        if (ktvAutoNext == null) {
            ktvAutoNext = new javax.swing.Timer(60000, e -> { ktvAutoNext.stop(); ktvFinishPending = false; next(); });
            ktvAutoNext.setRepeats(false);
        }
        ktvAutoNext.restart();
        showKtvResultPopup(pct);   /* KTV 式评分弹窗：上面数字分，下面字母评级 */
        /* 4.0.1 beta-①：录音棚窗口同步收分并登记作品 */
        if (studioDlg != null && studioDlg.isVisible()) studioDlg.onFinish(pct);
    }

    /** KTV 评分结果弹窗：深色渐变底，上方大数字分，下方大字母评级，点一下或 5 秒自动关 */
    private void showKtvResultPopup(double pct) {
        try {
            String grade = KtvEngine.grade(pct);
            Color gradeColor = pct >= 80 ? new Color(0x5C, 0xE0, 0xB0)
                    : pct >= 60 ? new Color(0xFF, 0xD1, 0x66) : new Color(0xFF, 0x6B, 0x6B);
            final JDialog dlg = new JDialog(frame, false);
            dlg.setUndecorated(true);
            JPanel p = new JPanel() {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g2.setPaint(new java.awt.GradientPaint(0, 0, new Color(0x14, 0x19, 0x2B),
                            getWidth(), getHeight(), new Color(0x22, 0x2E, 0x4C)));
                    g2.fillRect(0, 0, getWidth(), getHeight());
                    g2.setColor(new Color(0x3A, 0x4A, 0x72, 120));
                    g2.drawRoundRect(4, 4, getWidth() - 9, getHeight() - 9, 16, 16);
                    g2.dispose();
                }
            };
            p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
            JLabel letter = new JLabel(grade, SwingConstants.CENTER);
            letter.setFont(new Font("Microsoft YaHei", Font.BOLD, 88));
            letter.setForeground(new Color(0xFF, 0xE8, 0xA8));
            letter.setAlignmentX(Component.CENTER_ALIGNMENT);
            JLabel num = new JLabel(String.format("%.0f 分", pct), SwingConstants.CENTER);
            num.setFont(new Font("Microsoft YaHei", Font.BOLD, 40));
            num.setForeground(gradeColor);
            num.setAlignmentX(Component.CENTER_ALIGNMENT);
            JLabel tip = new JLabel("唱完啦！1 分钟后自动下一首（点一下关闭）", SwingConstants.CENTER);
            tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            tip.setForeground(new Color(0x9A, 0xA6, 0xBC));
            tip.setAlignmentX(Component.CENTER_ALIGNMENT);
            p.add(Box.createVerticalStrut(26));
            p.add(letter);
            p.add(Box.createVerticalStrut(6));
            p.add(num);
            p.add(Box.createVerticalStrut(14));
            p.add(tip);
            /* 段落评分明细：每句歌词 + 每句得分（KTV 机一样，唱完能看到哪句强哪句弱） */
            if (ktvLineDetail != null && !ktvLineDetail.isEmpty()) {
                JLabel detailTitle = new JLabel("段落明细（按唱到的顺序）", SwingConstants.CENTER);
                detailTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
                detailTitle.setForeground(new Color(0xFF, 0xD1, 0x66));
                detailTitle.setAlignmentX(Component.CENTER_ALIGNMENT);
                p.add(Box.createVerticalStrut(10));
                p.add(detailTitle);
                JPanel rows = new JPanel();
                rows.setOpaque(false);
                rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
                for (String item : ktvLineDetail) {
                    int bar = item.indexOf('|');
                    String text = bar > 0 ? item.substring(0, bar) : item;
                    String sc = bar > 0 ? item.substring(bar + 1) : "0";
                    double sv = 0;
                    try { sv = Double.parseDouble(sc); } catch (Exception ignored) {}
                    JLabel row = new JLabel("· " + text + "   " + sc + " 分", SwingConstants.LEFT);
                    row.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
                    row.setForeground(sv >= 80 ? new Color(0x5C, 0xE0, 0xB0) : sv >= 60 ? new Color(0xFF, 0xD1, 0x66) : new Color(0xFF, 0x8A, 0x8A));
                    row.setAlignmentX(Component.CENTER_ALIGNMENT);
                    rows.add(row);
                    rows.add(Box.createVerticalStrut(2));
                }
                JScrollPane sp = new JScrollPane(rows);
                sp.setOpaque(false);
                sp.getViewport().setOpaque(false);
                sp.setBorder(null);
                sp.setAlignmentX(Component.CENTER_ALIGNMENT);
                attachFastWheel(sp);
                sp.setPreferredSize(new java.awt.Dimension(330, Math.min(220, 18 * ktvLineDetail.size() + 12)));
                sp.setMaximumSize(new java.awt.Dimension(340, 220));
                p.add(sp);
                p.add(Box.createVerticalStrut(16));
            } else {
                p.add(Box.createVerticalStrut(24));
            }
            p.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { dlg.dispose(); }
            });
            dlg.setContentPane(p);
            dlg.setSize(360, 420);
            /* 强制屏幕正中央：不依赖主窗口位置（窗口在副屏/未激活时会偏） */
            java.awt.Dimension scrSize = java.awt.Toolkit.getDefaultToolkit().getScreenSize();
            dlg.setLocation((scrSize.width - dlg.getWidth()) / 2, (scrSize.height - dlg.getHeight()) / 2);
            javax.swing.Timer auto = new javax.swing.Timer(5000, e -> { if (dlg.isShowing()) dlg.dispose(); });
            auto.setRepeats(false);
            auto.start();
            dlg.setVisible(true);
        } catch (Exception ignored) {}
    }

    /** 伴唱导唱：基于当前变调生成 伴奏+人声(α) 混音 → 续播（与变调互通，人声同步变调） */
    private void mixGuide(Song s, int val) {
        if (val <= 0 || ktvGuideValL == null || !ktvActive) return;   /* 0=纯伴奏不重混 */
        File vocal = vocalCacheFile(s);
        if (!vocal.exists()) { ktvStatusL.setText("伴唱人声需先分离：点「AI人声」跑一次再拉滑杆"); return; }
        playKtvMix(s, ktvTranspose, val);
    }

    /** 评分主循环：位置 → 逐句评分（唱到哪句给哪句的分）+ 整曲累计 → 更新内嵌面板 → 结束评级 */
    private void ktvTick(Song s) {
        if (!ktvActive || ktvBox == null || !ktvBox.isVisible()) return;
        long durMs = (long) (s.duration * 1000);
        long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : ktvLastPos;
        ktvLastPos = pos;
        double ref = KtvEngine.refAt(ktvRef, pos);
        /* 逐句跟踪：句范围 t0..t1，句切换定格上一句分 */
        int lineIdx = -1;
        for (int i = 0; i < ktvLrc.size(); i++) {
            if (ktvLrc.get(i).timeMs <= pos + 60) lineIdx = i; else break;
        }
        if (lineIdx != ktvLineIdx) {
            if (ktvLineTotal > 0) {
                ktvLineScorePct = ktvLineScore / ktvLineTotal * 100;
                if (ktvLineIdx >= 0 && ktvLineIdx < ktvLrc.size() && ktvLineDetail != null) {
                    ktvLineDetail.add(ktvLrc.get(ktvLineIdx).text + "|" + String.format("%.0f", ktvLineScorePct));
                }
            }
            ktvLineScore = 0; ktvLineTotal = 0;
            ktvLineIdx = lineIdx;
        }
        /* 评分：参考音高 vs 当前唱的音高（歌词句由大播放页滚动面板高亮） */
        if (ref > 0) {
            double sc = KtvEngine.scoreFrame(ref, ktvPitch, ktvVol);
            if (ktvPitch > 0) {
                double semis = 12.0 * Math.log(ktvPitch / ref) / Math.log(2.0);
                ktvPitchL.setText(String.format("音高：%.0f Hz（参考 %.0f Hz，偏 %.1f 半音）", ktvPitch, ref, semis));
            } else {
                ktvPitchL.setText(String.format("参考：%.0f Hz — 唱起来！", ref));
            }
            ktvScore += sc;
            ktvTotal += 1;
            ktvLineScore += sc; ktvLineTotal += 1;   /* 句内全帧计入（含抢唱罚分），更接近 KTV 机判分 */
            double pct = ktvTotal > 0 ? ktvScore / ktvTotal * 100.0 : 0;
            pct = Math.max(0, Math.min(100, pct));
            if (ktvJump != null) ktvJump.setPitch(ref, ktvPitch, pct, ktvVol);
        } else if (ktvPitch > 0 && ktvVol > -48) {
            /* 参考旋律缺失（没分好人声）：降级成节奏+音量分，唱了就给基础分，别全程 0 分 */
            ktvScore += 0.6;
            ktvTotal += 1;
            ktvLineScore += 0.6; ktvLineTotal += 1;
            ktvPitchL.setText(String.format("音高：%.0f Hz（无参考，节奏分）", ktvPitch));
        }
        /* 结束：播放到尾部 → 出评级 */
        if (durMs > 1000 && pos >= durMs - 900) {
            double pct = ktvTotal > 0 ? ktvScore / ktvTotal * 100.0 : 0;
            finishKtv(pct);
            return;
        }
        /* 单句循环练唱：到句尾自动跳回句头，反复练这一句 */
        if (ktvPractice && lineIdx >= 0 && lineIdx < ktvLrc.size() && AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
            LrcLine ll = ktvLrc.get(lineIdx);
            long t1 = (lineIdx + 1 < ktvLrc.size()) ? ktvLrc.get(lineIdx + 1).timeMs : durMs;
            if (t1 > ll.timeMs && pos >= t1 - 150) {
                AudioEngine.seek(Math.max(0, ll.timeMs - 60));
                if (ktvStatusL != null) ktvStatusL.setText("练唱中：单句循环（再点「练唱」退出）");
            }
        }
    }

    /** 大播放页独立 KTV 模式开关：与正常页纯伴奏互不相通 */
    /** KTV 模式时隐藏频谱：频谱与动条功能重复，让出空间给歌词，动条紧贴评分条（4.0.1：叠加用户频谱开关） */
    private void syncKtvSpectrum() {
        updateNpSpectrumVisible();
    }

    /** 4.0.1：大播放页频谱可见性 = 用户开关 && 非 KTV 模式 */
    private void updateNpSpectrumVisible() {
        if (spectrumPanel != null) spectrumPanel.setVisible(npSpecOn && !npKaraOn);
    }

    /** 4.0.1：频谱按钮高亮态（开=白 / 关=灰） */
    private void refreshNpSpecBtn() {
        if (npSpecBtn != null) npSpecBtn.setForeground(npSpecOn ? Color.WHITE : new Color(0x66, 0x6E, 0x7C));
    }

    /** 4.1.4：主界面壁纸——选图片铺满背景（cover 模式，罩半透明白/深色遮罩保证可读） */
    private void pickMainWallpaper() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选择主界面壁纸图片");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("图片", "jpg", "jpeg", "png", "bmp"));
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        try {
            java.awt.Image img = ImageIO.read(f);
            if (img == null || img.getWidth(null) <= 0) {
                statusLabel.setText("壁纸加载失败：" + f.getName()); return;
            }
            if (bgPanel != null) bgPanel.setWallpaper(img);
            mainWallpaperPath = f.getAbsolutePath();
            saveState();
            statusLabel.setText("主界面壁纸已更换：" + f.getName());
        } catch (Exception ex) {
            statusLabel.setText("壁纸加载失败：" + ex.getMessage());
        }
    }

    /** 4.0.1：大播放页壁纸——点按钮弹菜单：选图片 / 移除壁纸 */
    private void chooseNpWallpaper(JComponent invoker) {
        JPopupMenu m = new JPopupMenu();
        JMenuItem pick = new JMenuItem("选择壁纸…");
        pick.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle("选择大播放页壁纸（图片）");
            fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("图片文件", "jpg", "jpeg", "png", "bmp", "gif", "webp"));
            if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                java.io.File f = fc.getSelectedFile();
                java.awt.Image img = new javax.swing.ImageIcon(f.getAbsolutePath()).getImage();
                if (img.getWidth(null) <= 0) { statusLabel.setText("壁纸加载失败：" + f.getName()); return; }
                npWallpaper = img;
                npWallpaperPathStr = f.getAbsolutePath();
                if (immersivePanel != null) immersivePanel.repaint();
                saveState();
                statusLabel.setText("大播放页壁纸已更换：" + f.getName());
            }
        });
        JMenuItem clear = new JMenuItem("移除壁纸");
        clear.addActionListener(e -> {
            npWallpaper = null;
            npWallpaperPathStr = "";
            if (immersivePanel != null) immersivePanel.repaint();
            saveState();
            statusLabel.setText("大播放页已恢复默认背景");
        });
        m.add(pick);
        m.add(clear);
        m.show(invoker, 0, invoker.getHeight());
    }

    private void npToggleKtv() {
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            statusLabel.setText("请先选择一首歌再开 KTV 模式");
            return;
        }
        Song s = songs.get(currentIndex);
        if (npKaraOn) {
            /* 关 KTV：恢复正常播放（不影响正常页纯伴奏状态） */
            npKaraOn = false;
            ktvMode = karaMode || npKaraOn;
            closeKtv();
            karaWavPath = null;
            syncKtvSpectrum();   /* 恢复频谱显示 */
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                resumeOriginalTrack(s);
            }
            statusLabel.setText("已退出 KTV 模式");
            return;
        }
        npKaraOn = true;
        ktvMode = true;
        syncKtvSpectrum();   /* KTV 模式：隐藏频谱，动条紧贴评分 */
        File v = karaCacheFile(s);
        if (v.exists()) {
            karaWavPath = v.getAbsolutePath();
            saveModeResume();
            modeSwitching = true;
            modeSwitchStart = System.currentTimeMillis();
            AudioEngine.play(v.getAbsolutePath());
            applyVolume();
            AudioEngine.setBalance(balanceSlider.getValue());
            for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
            applyModeResume();
            statusLabel.setText("KTV模式：" + s.display());
            maybeOpenKtv(s);   /* 人声已就绪才开评分；否则先自动分离人声 */
        } else {
            pipelineSong = s;
            pipelineStep = 1;
            startKaraokeSplit(s);
            statusLabel.setText("正在生成 KTV 伴奏（" + s.display() + "）…");
        }
    }

    private void toggleKaraokeMode() {
        cancelSpeedForMode();   /* 4.4：进纯伴奏/KTV，倍速自动回 1.0× */
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            statusLabel.setText("请先选择一首歌再开启纯伴奏");
            return;
        }
        Song s = songs.get(currentIndex);
        karaMode = !karaMode;
        ktvMode = karaMode || npKaraOn;   /* 正常页纯伴奏与大播放页 KTV 各自独立，谁开谁亮 */
        if (karaMode) {
            vocalMode = false;
            vocalWavPath = null;
            instMode = false;
            instWavPath = null;
        }
        updateModeButtonColor();
        if (!karaMode) {
            karaWavPath = null;
            if (karaBtn != null) karaBtn.setText("纯伴奏");
            closeKtv();
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                resumeOriginalTrack(s);
            }
            statusLabel.setText("已恢复原声");
            return;
        }
        File v = karaCacheFile(s);
        if (v.exists()) {
            karaWavPath = v.getAbsolutePath();
            saveModeResume();
            modeSwitching = true;
            modeSwitchStart = System.currentTimeMillis();
            AudioEngine.play(v.getAbsolutePath());
            applyVolume();
            AudioEngine.setBalance(balanceSlider.getValue());
            for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
            applyModeResume();
            statusLabel.setText("纯伴奏（KTV）：" + s.display());
            maybeOpenKtv(s);   /* 人声已就绪才开评分；否则先自动分离人声 */
        } else {
            pipelineSong = s;
            pipelineStep = 1;
            startKaraokeSplit(s);
        }
    }

    /** KTV：伴奏好了就看人声——分好了直接开评，没好就先亮面板显示分离进度，完了自动开评 */
    private void maybeOpenKtv(Song s) {
        if (!ktvMode || s == null) return;
        File voc = vocalCacheFile(s);
        if (voc.exists()) {
            openKtvWindow(s);
        } else if (!vocalWorking && !splitBusy) {
            /* 提前亮出评分面板，显示分离进度，避免用户以为卡住了 */
            if (ktvBox != null) {
                ktvBox.setVisible(true);
                if (ktvJump != null) ktvJump.setPitch(-1, -1, 0);
                ktvGradeL.setText(" ");
                ktvPitchL.setText(" ");
                ktvStatusL.setText("正在分离人声，稍后开始评分…");
                if (ktvGuide != null) ktvGuide.setValue(0);
                if (ktvGuideValL != null) ktvGuideValL.setText("0%");
            }
            statusLabel.setText("伴奏就绪，正在分离人声（用于评分和导唱）…");
            startVocalSplit(s);
        }
    }

    private void startKaraokeSplit(Song s) {
        if (karaWorking || splitBusy) { if (splitBusy) statusLabel.setText("已有分离任务进行中，请稍候…"); return; }
        karaWorking = true;
        splitBusy = true;
        final String out = karaCacheFile(s).getAbsolutePath();
        statusLabel.setText("纯伴奏分离中（首次约 2-5 分钟，模型只下载一次）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(VOCAL_DIR).mkdirs();
                    Process p = new ProcessBuilder(PYTHON, VOCAL_SPLITTER,
                            "--in", s.path, "--out", out, "--mode", "instrumental", "--ffmpeg", FFMPEG)
                            .redirectErrorStream(true).start();
                    drainWithProgress(p);
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                modeSwitching = true;
                modeSwitchStart = System.currentTimeMillis();
                karaWorking = false;
                splitBusy = false;
                try {
                    int code = get();
                    if (code == 0 && new File(out).exists()) {
                        if (ktvMode && currentIndex >= 0 && currentIndex < songs.size()
                                && songs.get(currentIndex).path.equals(s.path)) {
                            karaWavPath = out;
                            statusLabel.setText("纯伴奏分离完成，播放 KTV 版：" + s.display());
                            if (AudioEngine.AVAILABLE) {
                                modeSwitching = true;
                                modeSwitchStart = System.currentTimeMillis();
                                if (AudioEngine.play(out) != 0) { playFailed = true; modeSwitching = false; }
                                /* KTV：分离完从 00:00 开始，3-2-1 倒计时后开评分（人声在后台接力分离） */
                            }
                            startKtvCountdown(s);
                        } else {
                            statusLabel.setText("纯伴奏分离完成（已缓存）");
                        }
                    } else {
                        statusLabel.setText("纯伴奏分离失败，已保持原声");
                        karaMode = false;
                        npKaraOn = false;
                        ktvMode = false;
                        syncKtvSpectrum();
                        if (karaBtn != null) karaBtn.setText("纯伴奏");
                        if (npKaraBtn != null) npKaraBtn.setOn(false);
                    }
                } catch (Exception e) {
                    statusLabel.setText("纯伴奏分离异常");
                    karaMode = false;
                    npKaraOn = false;
                    ktvMode = false;
                    syncKtvSpectrum();
                    if (karaBtn != null) karaBtn.setText("纯伴奏");
                    if (npKaraBtn != null) npKaraBtn.setOn(false);
                }
                /* 全分离流水线：伴奏完成，按当前模式自动接力 */
                if (pipelineStep == 1 && pipelineSong != null) {
                    try {
                        if (get() == 0 && karaCacheFile(pipelineSong).exists()) {
                            if (ktvMode) {
                                /* KTV：伴奏就绪 → 接着分离人声（评分/导唱用） */
                                pipelineStep = 0;
                                Song ps = pipelineSong;
                                pipelineSong = null;
                                statusLabel.setText("伴奏版就绪，接着分离人声…");
                                startVocalSplit(ps);
                            } else if (instMode) {
                                pipelineStep = 2;
                                statusLabel.setText("伴奏版就绪，接着分离乐器版…");
                                startInstrumentalSplit(pipelineSong);
                            } else if (vocalMode) {
                                pipelineStep = 3;
                                statusLabel.setText("伴奏版就绪，接着分离人声版…");
                                startVocalSplit(pipelineSong);
                            } else { pipelineStep = 0; pipelineSong = null; }
                        } else { pipelineStep = 0; pipelineSong = null; }
                    } catch (Exception ignored) {}
                }
                queueNextSplitIfNeeded();
            }
        }.execute();
    }

    private void maybeAutoKaraoke(Song s) {
        if (!karaMode || s == null) return;
        File v = karaCacheFile(s);
        if (v.exists()) {
            karaWavPath = v.getAbsolutePath();
            statusLabel.setText("正在播放 纯伴奏 KTV 版：" + s.display());
            if (AudioEngine.AVAILABLE) AudioEngine.play(v.getAbsolutePath());
        } else {
            startKaraokeSplit(s);
            statusLabel.setText("正在播放：" + s.display() + "（纯伴奏未分离，正在处理…）");
        }
    }

    /** 分离完成后自动排队：仍在 AI 模式且当前歌没缓存，就接着分离它（一次只跑一个进程，不抢 CPU） */
    private void queueNextSplitIfNeeded() {
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        Song cur = songs.get(currentIndex);
        if (vocalMode && !vocalCacheFile(cur).exists()) { startVocalSplit(cur); return; }
        if (instMode && !instCacheFile(cur).exists()) { startInstrumentalSplit(cur); return; }
        if (karaMode && !karaCacheFile(cur).exists()) { startKaraokeSplit(cur); return; }
    }

    /* ==================== 混音台（4 轨独立音量，Demucs stems 输出） ==================== */
    /** 混音台分离前缀：歌手~歌名（旧 MD5 命名 6 轨自动迁移） */
    private String mixBase(Song s) {
        String friendly = friendlySongName(s);
        String base = MIX_DIR + "\\" + friendly;
        /* 迁移旧 MD5 命名 stems：新文件缺而旧文件在 → 改名复用 */
        if (!new File(base + "_vocals.wav").exists()) {
            String oldBase = MIX_DIR + "\\" + md5Hex(s.path);
            for (String st : MIX_STEMS) {
                File of = new File(oldBase + "_" + st + ".wav");
                if (of.exists()) {
                    try { of.renameTo(new File(base + "_" + st + ".wav")); } catch (Exception ignored) {}
                }
            }
        }
        return base;
    }
    private File mixStemFile(Song s, String stem) { return new File(mixBase(s) + "_" + stem + ".wav"); }
    private File mixResultFile(Song s) { return new File(mixBase(s) + "_mix.wav"); }
    private boolean mixStemsReady(Song s) {
        for (String stem : MIX_STEMS) if (!mixStemFile(s, stem).exists()) return false;
        return true;
    }

    private javax.swing.JFrame composerWin;      /* 编曲台独立窗口 */
    private ComposerPanel composerPanel;          /* 编曲台面板实例（列表一键扒谱直接落轨用） */

    /** 打开编曲台（独立 UTILITY 窗口，不占任务栏；关掉再开自动重建） */
    /* ================= 3.0 · D3 一键母带处理 ================= */
    private JDialog masterDlg;
    private JSlider masterLufsSlider, masterPeakSlider, masterWidthSlider;
    private JComboBox<String> masterRatioBox;
    private JLabel masterLufsVal, masterPeakVal, masterWidthVal, masterMeasLabel, masterStatus;
    private RoundedButton masterPreviewBtn, masterAbBtn, masterExportBtn;
    private RoundedButton masterMBToggle;          /* 4.2：多段压缩开关 */
    private MasterSpecPanel masterSpecPanel;       /* 4.2：处理前后频谱对比图 */
    private double masterSrcLufs = -70, masterSrcPeak = -99;
    private float[] masterSrcSpec;                 /* 4.2：当前曲目平均频谱（打开窗口时测量） */

    /** 一键母带对话框：测量 → 参数 → 预览/A-B/导出（全自研 DSP：LUFS 响度标准化 + 动态压缩 + 峰值限制） */
    private void openMasterDialog() {
        if (masterBusy) { statusLabel.setText("母带处理还在进行中，请稍候"); return; }
        if (currentIndex < 0 || songs.isEmpty()) { statusLabel.setText("请先选择一首歌曲"); return; }
        /* 窗口已开就先关掉重开（切歌后自动刷新成当前歌曲） */
        if (masterDlg != null && masterDlg.isDisplayable()) { masterDlg.dispose(); }
        final Song s = songs.get(currentIndex);
        final File src = new File(s.path);
        if (!src.exists()) { statusLabel.setText("找不到音频文件"); return; }

        masterDlg = new JDialog(frame, "一键母带处理", false);
        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(C_PANEL);
        root.setBorder(new EmptyBorder(16, 18, 16, 18));

        /* 标题区 */
        JPanel head = new JPanel(new BorderLayout(0, 4));
        head.setBackground(C_PANEL);
        JLabel title = new JLabel("一键母带处理");
        title.setFont(new Font("Microsoft YaHei", Font.BOLD, 15));
        title.setForeground(C_TEXT);
        head.add(title, BorderLayout.NORTH);
        JLabel sub = new JLabel("当前曲目：" + s.title + "　·　压缩 → 响度标准化 → 峰值限制（自研 DSP）");
        sub.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        sub.setForeground(C_SUB);
        head.add(sub, BorderLayout.SOUTH);
        root.add(head, BorderLayout.NORTH);

        /* 测量行 + 参数面板 */
        JPanel mid = new JPanel();
        mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
        mid.setBackground(C_PANEL);
        masterMeasLabel = new JLabel("当前响度：测量中…");
        masterMeasLabel.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        masterMeasLabel.setForeground(C_ACCENT);
        mid.add(masterMeasLabel);
        mid.add(Box.createVerticalStrut(8));

        JPanel params = new JPanel(new GridBagLayout());
        params.setBackground(C_PANEL2);
        params.setBorder(new EmptyBorder(12, 14, 12, 14));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(7, 8, 7, 8);
        gc.anchor = GridBagConstraints.WEST;

        JLabel l1 = new JLabel("目标响度"); l1.setForeground(C_TEXT); l1.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        masterLufsSlider = new JSlider(-20, -10, -14);
        masterLufsSlider.setPreferredSize(new Dimension(200, 30));
        masterLufsSlider.setUI(new RoundSliderUI(masterLufsSlider));   /* 聆境绿圆润滑杆（4.1.4） */
        masterLufsVal = new JLabel("-14 LUFS");
        masterLufsVal.setForeground(C_ACCENT); masterLufsVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        masterLufsSlider.addChangeListener(e -> masterLufsVal.setText(masterLufsSlider.getValue() + " LUFS"));
        gc.gridx = 0; gc.gridy = 0; params.add(l1, gc);
        gc.gridx = 1; params.add(masterLufsSlider, gc);
        gc.gridx = 2; params.add(masterLufsVal, gc);

        JLabel l2 = new JLabel("峰值上限"); l2.setForeground(C_TEXT); l2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        masterPeakSlider = new JSlider(-30, -5, -15);          /* 值 = dBFS×10（-1.5dB） */
        masterPeakSlider.setPreferredSize(new Dimension(200, 30));
        masterPeakSlider.setUI(new RoundSliderUI(masterPeakSlider));   /* 聆境绿圆润滑杆（4.1.4） */
        masterPeakVal = new JLabel("-1.5 dBFS");
        masterPeakVal.setForeground(C_ACCENT); masterPeakVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        masterPeakSlider.addChangeListener(e -> masterPeakVal.setText(String.format("%.1f dBFS", masterPeakSlider.getValue() / 10.0)));
        gc.gridx = 0; gc.gridy = 1; params.add(l2, gc);
        gc.gridx = 1; params.add(masterPeakSlider, gc);
        gc.gridx = 2; params.add(masterPeakVal, gc);

        JLabel l3 = new JLabel("压缩强度"); l3.setForeground(C_TEXT); l3.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        /* 圆角下拉按钮（和整体风格统一，不用默认丑下拉框） */
        final RoundedButton ratioBtn = new RoundedButton("标准（4:1）", C_ACCENT);
        ratioBtn.setMargin(new Insets(2, 12, 2, 12));
        ratioBtn.setPreferredSize(new Dimension(130, 28));
        final String[] ratios = new String[]{"轻（2:1）", "标准（4:1）", "强力（8:1）"};
        ratioBtn.addActionListener(e -> {
            JPopupMenu menu = new JPopupMenu();
            for (String r : ratios) {
                JMenuItem item = new JMenuItem(r);
                item.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
                item.addActionListener(ev -> {
                    ratioBtn.setText(r);
                    masterRatioBox.setSelectedItem(r);
                });
                menu.add(item);
            }
            menu.show(ratioBtn, 0, ratioBtn.getHeight());
        });
        masterRatioBox = new JComboBox<>(ratios);
        masterRatioBox.setSelectedIndex(1);
        masterRatioBox.setVisible(false);   /* 隐藏真实下拉框，只用按钮触发 */
        gc.gridx = 0; gc.gridy = 2; params.add(l3, gc);
        gc.gridx = 1; params.add(ratioBtn, gc);

        /* 4.2：声场宽度（mid/side 立体声增强，0.5x~1.8x） */
        JLabel l4 = new JLabel("声场宽度"); l4.setForeground(C_TEXT); l4.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        masterWidthSlider = new JSlider(50, 180, 100);
        masterWidthSlider.setPreferredSize(new Dimension(200, 30));
        masterWidthSlider.setUI(new RoundSliderUI(masterWidthSlider));
        masterWidthVal = new JLabel("1.0x");
        masterWidthVal.setForeground(C_ACCENT); masterWidthVal.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        masterWidthSlider.addChangeListener(e -> masterWidthVal.setText(String.format("%.1fx", masterWidthSlider.getValue() / 100.0)));
        gc.gridx = 0; gc.gridy = 3; params.add(l4, gc);
        gc.gridx = 1; params.add(masterWidthSlider, gc);
        gc.gridx = 2; params.add(masterWidthVal, gc);

        mid.add(params);

        /* 4.2：多段压缩开关（三频段独立压缩，低音保节奏/中频保人声/高频收毛刺） */
        JPanel mbRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        mbRow.setOpaque(false);
        final JLabel mbHint = new JLabel("低音保节奏 · 中频保人声 · 高频收毛刺");
        mbHint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        mbHint.setForeground(C_SUB);
        masterMBToggle = new RoundedButton("多段压缩", new Color(0x2A3B4C));
        masterMBToggle.setMargin(new Insets(3, 14, 3, 14));
        masterMBToggle.setPreferredSize(new Dimension(120, 28));
        masterMBToggle.setOn(true);   /* 默认开启：选中态 = 主题色高亮 */
        masterMBToggle.setToolTipText("三频段（低/中/高）独立压缩：低音稳节奏、人声保清晰、高频收毛刺；关 = 旧版单段压缩");
        masterMBToggle.addActionListener(ev -> {
            boolean on = !masterMBToggle.isChosen();
            masterMBToggle.setOn(on);
            mbHint.setText(on ? "低音保节奏 · 中频保人声 · 高频收毛刺" : "单段压缩（旧版）");
        });
        mbRow.add(masterMBToggle);
        mbRow.add(mbHint);
        mid.add(mbRow);
        mid.add(Box.createVerticalStrut(6));

        /* 4.2：处理前后频谱对比图（打开时只显示原曲，预览/导出后显示母带曲线） */
        masterSpecPanel = new MasterSpecPanel();
        masterSpecPanel.setPreferredSize(new Dimension(480, 150));
        masterSpecPanel.setToolTipText("频谱对比：灰/蓝 = 原曲，金色 = 母带版。横轴 20Hz~20kHz 对数刻度");
        mid.add(masterSpecPanel);

        root.add(mid, BorderLayout.CENTER);

        /* 底部：按钮 + 状态 */
        JPanel south = new JPanel(new BorderLayout(0, 8));
        south.setBackground(C_PANEL);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        btns.setBackground(C_PANEL);
        JButton autoBtn = new RoundedButton("一键母带", new Color(0x4CAF50));
        autoBtn.setToolTipText("自动分析音频响度/动态/峰值，一键设置最佳母带参数");
        autoBtn.addActionListener(e -> {
            autoBtn.setEnabled(false);
            masterStatus.setText("正在分析音频…");
            /* 动态取当前歌曲（切歌后自动更新） */
            if (currentIndex < 0 || currentIndex >= songs.size()) { masterStatus.setText("没有选中歌曲"); autoBtn.setEnabled(true); return; }
            final Song curSong = songs.get(currentIndex);
            final File curSrc = new File(curSong.path);
            if (!curSrc.exists()) { masterStatus.setText("找不到音频文件"); autoBtn.setEnabled(true); return; }
            new SwingWorker<double[], Void>() {
                private String errMsg = "";
                @Override protected double[] doInBackground() {
                    try {
                        double[] adv = aiMasterAdvice.get(curSong.path);
                        if (adv != null) return new double[]{adv[0], adv[1], adv[2], adv[3], adv[4], 1.0};   /* 末尾 1 = 来自 AI 分析 */
                        File wav = ensureWavForMaster(curSrc);
                        int[] srA = new int[1];
                        float[][] data = MasteringEngine.readWav(wav, srA);
                        double lufs = MasteringEngine.measureLUFS(data, srA[0]);
                        double peak = MasteringEngine.peakDb(data);
                        return new double[]{lufs, peak, 0, 0, 0, 0};
                    } catch (Exception ex) {
                        errMsg = ex.getMessage();
                        return null;
                    }
                }
                @Override protected void done() {
                    try {
                        double[] r = get();
                        if (r == null) { masterStatus.setText("分析失败：" + errMsg); autoBtn.setEnabled(true); return; }
                        if (r[5] == 1.0) {
                            /* AI 频谱分析已顺带算好参数：直接套用并预填滑块 */
                            int targetLufs = (int) Math.round(r[0]);
                            int peakCeil = (int) Math.round(r[1] * 10);
                            int ratioIdx = r[2] <= 2.5 ? 0 : (r[2] <= 5.5 ? 1 : 2);
                            masterLufsSlider.setValue(targetLufs);
                            masterPeakSlider.setValue(peakCeil);
                            masterRatioBox.setSelectedIndex(ratioIdx);
                            ratioBtn.setText(ratios[ratioIdx]);
                            if (masterWidthSlider != null) masterWidthSlider.setValue((int) Math.round(r[4] * 100));
                            masterMeasLabel.setText("AI 频谱分析已完成：参数按这首歌自动配好");
                            masterStatus.setText("已套用 AI 分析参数，点「母带预览」试听");
                            autoBtn.setEnabled(true);
                            return;
                        }
                        double lufs = r[0], peak = r[1];
                        int targetLufs = -14;
                        int peakCeil = -10;
                        int ratioIdx = 1;
                        if (lufs > -8) { ratioIdx = 0; targetLufs = -12; }
                        else if (lufs < -18) { ratioIdx = 2; targetLufs = -14; }
                        if (peak > -0.5) peakCeil = -8;
                        else if (peak < -3) peakCeil = -15;
                        masterLufsSlider.setValue(targetLufs);
                        masterPeakSlider.setValue(peakCeil);
                        masterRatioBox.setSelectedIndex(ratioIdx);
                        ratioBtn.setText(ratios[ratioIdx]);
                        masterMeasLabel.setText(String.format("当前响度：%.1f LUFS　峰值：%.1f dBFS（已自动调参）", lufs, peak));
                        masterStatus.setText("已自动设置最佳参数，点「母带预览」试听");
                    } catch (Exception ex) {}
                    autoBtn.setEnabled(true);
                }
            }.execute();
        });
        masterPreviewBtn = new RoundedButton("母带预览", C_ACCENT);
        masterPreviewBtn.setToolTipText("处理并试听母带效果（在原曲位置续播）");
        masterAbBtn = new RoundedButton("对比母带", Theme.col(0xE0A84C, 0x9A6A1F));
        masterAbBtn.setEnabled(false);
        masterAbBtn.setToolTipText("A/B 对比：原曲 ↔ 母带 同一位置切换");
        masterExportBtn = new RoundedButton("导出母带", C_ACCENT2);
        masterExportBtn.setToolTipText("保存母带版 WAV（可自定义文件名）");
        btns.add(autoBtn); btns.add(masterPreviewBtn); btns.add(masterAbBtn); btns.add(masterExportBtn);
        south.add(btns, BorderLayout.NORTH);
        masterStatus = new JLabel("设置好参数后点「母带预览」试听");
        masterStatus.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        masterStatus.setForeground(C_SUB);
        south.add(masterStatus, BorderLayout.SOUTH);
        root.add(south, BorderLayout.SOUTH);

        masterPreviewBtn.addActionListener(e -> {
            if (currentIndex < 0 || currentIndex >= songs.size()) { statusLabel.setText("没有选中歌曲"); return; }
            Song cur = songs.get(currentIndex);
            masterPreview(cur, new File(cur.path));
        });
        masterAbBtn.addActionListener(e -> {
            if (currentIndex < 0 || currentIndex >= songs.size()) { return; }
            masterAbToggle(songs.get(currentIndex));
        });
        masterExportBtn.addActionListener(e -> {
            if (currentIndex < 0 || currentIndex >= songs.size()) { statusLabel.setText("没有选中歌曲"); return; }
            Song cur = songs.get(currentIndex);
            masterExport(cur, new File(cur.path));
        });

        masterDlg.setContentPane(root);
        masterDlg.pack();
        masterDlg.setLocationRelativeTo(frame);
        masterDlg.setVisible(true);

        /* 后台测量当前曲目响度/峰值 + 平均频谱 */
        new SwingWorker<Void, Void>() {
            @Override protected Void doInBackground() {
                try {
                    if (currentIndex < 0 || currentIndex >= songs.size()) return null;
                    File curSrc = new File(songs.get(currentIndex).path);
                    if (!curSrc.exists()) return null;
                    int[] srA = new int[1];
                    float[][] d = MasteringEngine.readWav(ensureWavForMaster(curSrc), srA);
                    int sr = srA[0];
                    masterSrcLufs = MasteringEngine.measureLUFS(d, sr);
                    double pk = 0;
                    for (float[] c : d) for (float v : c) pk = Math.max(pk, Math.abs(v));
                    masterSrcPeak = 20 * Math.log10(pk + 1e-12);
                    masterSrcSpec = MasteringEngine.averageSpectrum(d, sr);
                } catch (Exception ex) { masterSrcLufs = -70; masterSrcPeak = -99; masterSrcSpec = null; }
                return null;
            }
            @Override protected void done() {
                masterMeasLabel.setText(String.format("当前响度：%.1f LUFS　　峰值：%.1f dBFS",
                        masterSrcLufs, masterSrcPeak));
                if (masterSpecPanel != null) masterSpecPanel.setData(masterSrcSpec, null);
            }
        }.execute();
    }

    /** 4.0.1：母带引擎只认 wav —— flac/mp3 直接读会 UnsupportedAudioFileException，先 ffmpeg 转成临时 wav */
    private File ensureWavForMaster(File src) throws Exception {
        if (src.getName().toLowerCase().endsWith(".wav")) return src;
        File tmp = new File(System.getProperty("java.io.tmpdir"),
                "lingjing_master_src_" + System.currentTimeMillis() + ".wav");
        Process p = new ProcessBuilder(FFMPEG, "-y", "-i", src.getAbsolutePath(),
                "-ar", "44100", "-ac", "2", tmp.getAbsolutePath())
                .redirectErrorStream(true).start();
        readAll(p.getInputStream());
        if (p.waitFor() != 0 || !tmp.exists())
            throw new Exception("非 wav 格式转码失败，无法母带处理");
        return tmp;
    }

    private void masterPreview(final Song s, final File src) {
        if (masterBusy) return;
        masterBusy = true;
        masterPreviewBtn.setEnabled(false);
        masterStatus.setText("母带处理中…（歌曲越长越久，请稍候）");
        final double target = masterLufsSlider.getValue();
        final double ceil = masterPeakSlider.getValue() / 10.0;
        final int idx = masterRatioBox.getSelectedIndex();
        final double ratio = idx == 0 ? 2.0 : idx == 1 ? 4.0 : 8.0;
        final double thresh = idx == 0 ? -18.0 : idx == 1 ? -16.0 : -12.0;
        final double width = masterWidthSlider.getValue() / 100.0;
        final boolean multiband = masterMBToggle.isChosen();
        new SwingWorker<MasteringEngine.MasterResult, Void>() {
            @Override protected MasteringEngine.MasterResult doInBackground() throws Exception {
                return MasteringEngine.master(ensureWavForMaster(src), target, ceil, ratio, thresh, width, multiband);   /* 4.0.1：非 wav 先转码 */
            }
            @Override protected void done() {
                masterBusy = false;
                masterPreviewBtn.setEnabled(true);
                try {
                    MasteringEngine.MasterResult mr = get();
                    if (masterSpecPanel != null) masterSpecPanel.setData(mr.specIn, mr.specOut);
                    File tmp = new File(System.getProperty("java.io.tmpdir"), "lingjing_master_preview.wav");
                    MasteringEngine.writeWav16(tmp, mr.data, mr.sampleRate);
                    masterPreviewFile = tmp;
                    long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : 0;
                    masterABPos = Math.max(0, pos);
                    if (AudioEngine.AVAILABLE) {
                        AudioEngine.play(tmp.getAbsolutePath());
                        if (masterABPos > 0) seekAfterPlay(masterABPos);
                    }
                    masterPreviewIsCurrent = true;
                    masterAbBtn.setEnabled(true);
                    masterAbBtn.setText("对比原曲");
                    masterStatus.setText(String.format("母带完成：%.1f → %.1f LUFS，峰值 %.1f dBFS，增益 %.1f dB（正在试听）",
                            mr.lufsIn, mr.lufsOut, mr.peakOut, mr.gainAppliedDb));
                } catch (Exception ex) {
                    masterStatus.setText("母带处理失败：" + ex.getMessage());
                }
            }
        }.execute();
    }

    private void masterAbToggle(final Song s) {
        if (masterPreviewFile == null) { masterStatus.setText("请先点「母带预览」再对比"); return; }
        if (masterPreviewIsCurrent) {
            long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : 0;
            masterABPos = Math.max(0, pos);
            playNormalTranspose(s, 0);          /* 切回原曲同位置 */
            masterPreviewIsCurrent = false;
            masterAbBtn.setText("对比母带");
            masterStatus.setText("A/B：正在听原曲（再点切回母带）");
        } else {
            long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : 0;
            masterABPos = Math.max(0, pos);
            if (AudioEngine.AVAILABLE) {
                AudioEngine.play(masterPreviewFile.getAbsolutePath());
                if (masterABPos > 0) seekAfterPlay(masterABPos);
            }
            masterPreviewIsCurrent = true;
            masterAbBtn.setText("对比原曲");
            masterStatus.setText("A/B：正在听母带（再点切回原曲）");
        }
    }

    private void masterExport(final Song s, final File src) {
        if (masterBusy) return;
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("导出母带 WAV");
        String base = s.title.replaceAll("[\\\\/:*?\"<>|]", "_");
        int dot = base.lastIndexOf('.');
        if (dot > 0 && base.length() - dot <= 5) base = base.substring(0, dot);
        fc.setSelectedFile(new File(base + "_母带.wav"));
        if (fc.showSaveDialog(masterDlg) != JFileChooser.APPROVE_OPTION) return;
        File out = fc.getSelectedFile();
        if (!out.getName().toLowerCase().endsWith(".wav"))
            out = new File(out.getParentFile(), out.getName() + ".wav");
        masterBusy = true;
        masterExportBtn.setEnabled(false);
        masterStatus.setText("正在导出母带…");
        final File fOut = out;
        final double target = masterLufsSlider.getValue();
        final double ceil = masterPeakSlider.getValue() / 10.0;
        final int idx = masterRatioBox.getSelectedIndex();
        final double ratio = idx == 0 ? 2.0 : idx == 1 ? 4.0 : 8.0;
        final double thresh = idx == 0 ? -18.0 : idx == 1 ? -16.0 : -12.0;
        final double width = masterWidthSlider.getValue() / 100.0;
        final boolean multiband = masterMBToggle.isChosen();
        new SwingWorker<MasteringEngine.MasterResult, Void>() {
            @Override protected MasteringEngine.MasterResult doInBackground() throws Exception {
                MasteringEngine.MasterResult mr = MasteringEngine.master(ensureWavForMaster(src), target, ceil, ratio, thresh, width, multiband);   /* 4.0.1：非 wav 先转码 */
                MasteringEngine.writeWav16(fOut, mr.data, mr.sampleRate);
                return mr;
            }
            @Override protected void done() {
                masterBusy = false;
                masterExportBtn.setEnabled(true);
                try {
                    MasteringEngine.MasterResult mr = get();
                    if (masterSpecPanel != null) masterSpecPanel.setData(mr.specIn, mr.specOut);
                    masterStatus.setText("母带已导出 → " + fOut.getName()
                            + String.format("（%.1f → %.1f LUFS）", mr.lufsIn, mr.lufsOut));
                } catch (Exception ex) {
                    masterStatus.setText("导出失败：" + ex.getMessage());
                }
            }
        }.execute();
    }

    /* ================= 4.2 母带升级：处理前后频谱对比图（自绘） ================= */
    /** 显示 64 对数频段（20Hz~20kHz）两条平均频谱曲线：原曲（灰蓝）vs 母带（金色） */
    class MasterSpecPanel extends JPanel {
        private float[] in, out;
        private static final int BINS = 64;
        private static final double F_MIN = 20.0, F_MAX = 20000.0;
        private static final double DB_MIN = -100.0, DB_MAX = 0.0;
        MasterSpecPanel() {
            setBackground(C_PANEL2);
        }
        void setData(float[] in, float[] out) {
            this.in = in; this.out = out;
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int padL = 34, padR = 10, padT = 16, padB = 20;
            int pw = w - padL - padR, ph = h - padT - padB;
            if (pw <= 10 || ph <= 10) return;
            g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
            /* 网格 + 刻度 */
            g2.setColor(new Color(60, 75, 90));
            for (int d = -80; d <= 0; d += 20) {
                int y = padT + (int) ((DB_MAX - d) / (DB_MAX - DB_MIN) * ph);
                g2.drawLine(padL, y, w - padR, y);
                g2.setColor(new Color(150, 165, 180));
                g2.drawString(d + "", 2, y + 3);
                g2.setColor(new Color(60, 75, 90));
            }
            double[] ticks = new double[]{20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000};
            g2.setColor(new Color(150, 165, 180));
            for (double f : ticks) {
                int x = padL + (int) (freqX(f) * pw);
                g2.drawLine(x, padT, x, h - padB);
                String label = f >= 1000 ? (int) (f / 1000) + "k" : (int) f + "";
                g2.drawString(label, x - 6, h - 6);
            }
            /* 原曲曲线（灰蓝） */
            if (in != null) drawCurve(g2, in, pw, ph, padL, padT, new Color(140, 160, 185), 2.0f);
            /* 母带曲线（金色） */
            if (out != null) drawCurve(g2, out, pw, ph, padL, padT, new Color(0xE0A84C), 2.6f);
            /* 图例 */
            int lx = padL + 8;
            g2.setColor(new Color(140, 160, 185)); g2.fillRect(lx, padT + 6, 18, 3);
            g2.setColor(new Color(200, 210, 220)); g2.drawString("原曲", lx + 22, padT + 10);
            if (out != null) {
                g2.setColor(new Color(0xE0A84C)); g2.fillRect(lx + 70, padT + 6, 18, 3);
                g2.setColor(new Color(200, 210, 220)); g2.drawString("母带", lx + 92, padT + 10);
            }
        }
        private double freqX(double f) {
            return Math.log(f / F_MIN) / Math.log(F_MAX / F_MIN);
        }
        private void drawCurve(Graphics2D g2, float[] spec, int pw, int ph, int padL, int padT, Color c, float wdt) {
            g2.setColor(c);
            g2.setStroke(new BasicStroke(wdt, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            Path2D p = new Path2D.Double();
            boolean first = true;
            int n = Math.min(spec.length, BINS);
            for (int b = 0; b < n; b++) {
                double f = F_MIN * Math.pow(F_MAX / F_MIN, (double) b / (BINS - 1));
                double x = padL + freqX(f) * pw;
                double v = spec[b];
                if (v < DB_MIN) v = DB_MIN;
                if (v > DB_MAX) v = DB_MAX;
                double y = padT + (DB_MAX - v) / (DB_MAX - DB_MIN) * ph;
                if (first) { p.moveTo(x, y); first = false; }
                else p.lineTo(x, y);
            }
            g2.draw(p);
        }
    }

    private void openComposer() {
        if (composerWin == null || !composerWin.isDisplayable()) {
            composerWin = new javax.swing.JFrame("编曲台 — 多轨作曲");
            composerWin.setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
            composerWin.setType(java.awt.Window.Type.UTILITY);
            composerPanel = new ComposerPanel();
            /* 关编曲台窗口时自动停止播放，避免声音还在响 */
            composerWin.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override public void windowClosing(java.awt.event.WindowEvent e) {
                    try { composerPanel.stopPlay(); } catch (Throwable ignored) {}
                }
            });
            composerPanel.startAutoSave();                       /* 4.0 全局大4：后台自动快照 */
            composerPanel.checkAutoSaveRecover();                /* 4.0 全局大4：崩溃快照恢复提示 */
            ComposerPanel.applyTheme();   /* 3.0：编曲台配色跟随主程序当前主题（专业深灰蓝） */
            composerPanel.onMinimize = () -> composerWin.setVisible(false);   /* 工具栏「最小化」= 收起，按钮再点恢复 */
            composerWin.setContentPane(composerPanel);
            /* 窗口图标：钢琴图标（与独立版一致，优先随包 composer 目录） */
            java.io.File ic = new java.io.File(BASE_DIR, "composer\\piano_icon.png");
            if (!ic.exists()) ic = new java.io.File(BASE_DIR, "..\\composer\\piano_icon.png");
            if (!ic.exists()) ic = new java.io.File(BASE_DIR, "..\\..\\composer\\piano_icon.png");
            if (ic.exists()) composerWin.setIconImage(new javax.swing.ImageIcon(ic.getAbsolutePath()).getImage());
            composerWin.pack();
            composerWin.setSize(1180, 760);                                /* 4.0.3：专业 DAW 宽幅窗口（原 1040x680） */
            composerWin.setMinimumSize(new java.awt.Dimension(960, 600));  /* 最小尺寸：拖不扁、最大化正常 */
            /* 防拖窄：用户把窗口拖到比最小尺寸还小（编辑区会被压没）时自动弹回 */
            composerWin.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override public void componentResized(java.awt.event.ComponentEvent e) {
                    int w = composerWin.getWidth(), h = composerWin.getHeight();
                    if (w < 960 || h < 600) {
                        composerWin.setSize(Math.max(960, w), Math.max(600, h));
                    }
                }
            });
            /* 屏幕居中弹出 */
            composerWin.setLocation(
                    (java.awt.Toolkit.getDefaultToolkit().getScreenSize().width - composerWin.getWidth()) / 2,
                    Math.max(20, (java.awt.Toolkit.getDefaultToolkit().getScreenSize().height - composerWin.getHeight()) / 2));
        }
        if (composerWin.isVisible()) {
            composerWin.toFront();
        } else {
            /* 被拖窄/收窄过：打开时恢复完整尺寸，保证编辑区可用 */
            if (composerWin.getWidth() < 800 || composerWin.getHeight() < 520) {
                composerWin.setSize(1040, 680);
            }
            composerWin.setVisible(true);
            composerWin.toFront();
        }
    }

    /** 打开混音台：当前歌 4 轨就绪则直接可用；否则先分离（进度显示在状态栏） */
    private void openMixDialog() {
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            JOptionPane.showMessageDialog(frame, "请先选择一首歌", "混音台", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Song s = songs.get(currentIndex);
        /* 4.0.1：分离任务进行中时，已就绪的歌仍可打开混音台预览；只有当前歌未分离才提示等待 */
        if (mixWorking && !mixStemsReady(s)) { statusLabel.setText("混音台分离中，请稍候…"); return; }
        if (mixDialog == null || !mixDialog.isDisplayable()) buildMixDialog();
        if (mixFxDialog == null || !mixFxDialog.isDisplayable()) buildMixFxDialog();
        if (!mixStemsReady(s)) {
            statusLabel.setText("混音台：首次使用需 AI 分离 6 轨（人声/鼓/贝斯/旋律/吉他/钢琴，约几分钟）…");
            startMixSplit(s);
            return;
        }
        refreshMixFiles(s);
        enterMixLoop();   /* 混音台期间强制单曲循环，实时预览不被打断 */
        showMixWindows();
    }

    /** 4.0.1：两窗一起显示并错开摆放（分离窗居中，效果窗在其右侧） */
    private void showMixWindows() {
        if (mixDialog == null || !mixDialog.isDisplayable()) buildMixDialog();
        if (mixFxDialog == null || !mixFxDialog.isDisplayable()) buildMixFxDialog();
        mixDialog.setVisible(true);
        try { mixFxDialog.setVisible(true); } catch (Throwable t) { System.err.println("[混音台] 效果窗显示异常: " + t); }
        /* 延迟到 EDT 布局完成后取坐标，防止 setVisible 刚调用窗口尺寸未定导致仍重叠；
         * 智能摆放：右侧放不下就放下方，再不行就收进屏幕内（防效果窗被摆到屏幕外"消失"）；
         * 4.0.1：效果窗已有记忆位置（用户自己拖过）→ 不自动错位，尊重用户摆放 */
        SwingUtilities.invokeLater(() -> {
            try {
                if (mixDialog.isShowing() && mixFxDialog != null) {
                    if (new java.io.File(MIX_FX_WINDOW_FILE).exists()) return;
                    java.awt.Point mp2 = mixDialog.getLocationOnScreen();
                    int fxX = mp2.x + mixDialog.getWidth() + 14;
                    int fxY = mp2.y;
                    java.awt.Dimension scr = java.awt.Toolkit.getDefaultToolkit().getScreenSize();
                    int fxW = mixFxDialog.getWidth(), fxH = mixFxDialog.getHeight();
                    if (fxX + fxW > scr.width - 20) { fxX = mp2.x; fxY = mp2.y + mixDialog.getHeight() + 14; }
                    if (fxY + fxH > scr.height - 20) {
                        fxX = Math.max(20, scr.width - fxW - 20);
                        fxY = Math.max(20, scr.height - fxH - 20);
                    }
                    mixFxDialog.setLocation(fxX, fxY);
                }
            } catch (Throwable ignored) {}
        });
    }

    /** 分离当前歌的 4 轨（stems 模式），完成后自动打开混音台 */
    private void startMixSplit(final Song s) {
        if (mixWorking || splitBusy) { if (splitBusy) statusLabel.setText("已有分离任务进行中，请稍候…"); return; }
        mixWorking = true;
        splitBusy = true;
        final String base = mixBase(s);
        statusLabel.setText("混音台：AI 分离 6 轨中（首次约 2-5 分钟，之后缓存秒开）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(MIX_DIR).mkdirs();
                    Process p = new ProcessBuilder(PYTHON, VOCAL_SPLITTER,
                            "--in", s.path, "--out", base, "--mode", "stems",
                            "--model", "htdemucs_6s", "--ffmpeg", FFMPEG)
                            .redirectErrorStream(true).start();
                    drainWithProgress(p);
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                mixWorking = false;
                splitBusy = false;
                try {
                    if (get() == 0 && mixStemsReady(s)) {
                        statusLabel.setText("混音台 6 轨分离完成，可开始调音");
                        refreshMixFiles(s);
                        enterMixLoop();   /* 分离完成自动打开混音台，同样进入单曲循环 */
                        showMixWindows();   /* 4.0.1：分离完成两窗一起开（修复效果窗消失） */
                    } else {
                        statusLabel.setText("混音台分离失败，请稍后重试");
                    }
                } catch (Exception e) {
                    statusLabel.setText("混音台分离异常");
                }
            }
        }.execute();
    }

    /** 把当前歌各轨路径装入混音台并启用滑杆（同时加载波形）；V2 控件一并复位 */
    private void refreshMixFiles(Song s) {
        for (int i = 0; i < MIX_N; i++) mixStemFiles[i] = mixStemFile(s, MIX_STEMS[i]);
        for (int i = 0; i < MIX_N; i++) {
            mixSliders[i].setValue(0.5);
            mixSliders[i].setDefaultValue(0.5);
            mixValLabels[i].setText("100%");
            if (mixPans[i] != null) mixPans[i].setValue(0.5);
            if (mixPanLabels[i] != null) mixPanLabels[i].setText("中");
            if (mixSoloBtns[i] != null) mixSoloBtns[i].setSelected(false);
            if (mixMuteBtns[i] != null) mixMuteBtns[i].setSelected(false);
        }
        if (mixReverbSlider != null) mixReverbSlider.setValue(0);
        if (mixDelaySlider != null) mixDelaySlider.setValue(0);
        if (mixLoudToggle != null) { mixLoudToggle.setSelected(false); mixLoudOn = false; }
        for (int i = 0; i < MIX_N; i++) mixLoudGains[i] = 0.0;   /* 响度增益随歌重置 */
        if (mixWave != null) {
            /* 波形加载在后台线程跑：读各轨 wav（几十 MB）不能卡 UI 线程 */
            new Thread(() -> {
                for (int i = 0; i < MIX_N; i++) {
                    float[][] prof = new float[2][2000];
                    if (mixStemFiles[i] != null && mixStemFiles[i].exists()) loadWaveProfile(mixStemFiles[i], prof);
                    final int idx = i;
                    SwingUtilities.invokeLater(() -> mixWave.setProfile(idx, prof));
                }
            }).start();
        }
    }

    /** 构建混音台 V2 对话框：波形区 + 4 行（独奏/静音/音量/声像）+ 预设 + 效果 + 应用/导出 */
    private void buildMixDialog() {
        /* 独立 JFrame：主窗口最小化/切换时混音台不受影响，可一直操作 */
        mixDialog = new javax.swing.JFrame("混音台 3.0 — 专业调音台");
        mixDialog.setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
        /* 工具窗口类型：任务栏/Alt-Tab 只显示主窗口一个项（父子统一），混音台仍独立工作 */
        mixDialog.setType(java.awt.Window.Type.UTILITY);
        Song ms = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(12, 14, 12, 14));
        mixWave = new WavePanel();
        /* 进度行：混音台模态锁着主窗口，调音时直接在台内拖进度 */
        JPanel prog = new JPanel(new BorderLayout(6, 0));
        mixSeek = new JSlider(0, 1000, 0);
        mixSeek.setToolTipText("拖动跳转播放进度（调音的同时控制播放位置）");
        mixTimeL = new JLabel("00:00 / 00:00", SwingConstants.RIGHT);
        mixTimeL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        mixTimeL.setPreferredSize(new Dimension(120, 22));
        mixSeek.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { mixSeeking = true; }
            @Override public void mouseReleased(MouseEvent e) {
                mixSeeking = false;
                if (AudioEngine.AVAILABLE) {
                    long dur = AudioEngine.getDuration();
                    if (dur > 0) AudioEngine.seek((long) (dur * mixSeek.getValue() / 1000.0));
                }
                syncMixSeek();
            }
        });
        prog.add(mixSeek, BorderLayout.CENTER);
        prog.add(mixTimeL, BorderLayout.EAST);
        JPanel northBox = new JPanel(new BorderLayout(0, 6));
        /* 2.0 顶部信息行：歌名 + BPM + 单曲循环提示（专业调音台抬头） */
        JPanel info = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        info.setOpaque(false);
        JLabel songLab = new JLabel("混音台 3.0 · " + (ms != null ? ms.display() : ""));
        songLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        songLab.setForeground(C_TEXT);
        info.add(songLab);
        mixBpmLabel = new JLabel("");
        mixBpmLabel.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        mixBpmLabel.setForeground(C_ACCENT);
        info.add(mixBpmLabel);
        JLabel loopLab = new JLabel("● 单曲循环调音中");
        loopLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        loopLab.setForeground(C_SUB);
        info.add(loopLab);
        Double mb = (ms != null) ? bpmCache.get(ms.path) : null;
        mixBpmLabel.setText((mb == null || mb <= 0) ? "BPM --" : "BPM " + Math.round(mb));
        northBox.add(info, BorderLayout.NORTH);
        northBox.add(prog, BorderLayout.CENTER);
        northBox.add(mixWave, BorderLayout.SOUTH);
        root.add(northBox, BorderLayout.NORTH);
        /* 进度刷新定时器（对话框可见时每 800ms 同步一次） */
        javax.swing.Timer seekTimer = new javax.swing.Timer(800, e -> syncMixSeek());
        seekTimer.start();
        /* 专业调音台通道条：6 轨 + MASTER 主控（竖推子 + VU 电平表），真调音台样式 */
        JPanel chans = new JPanel(new GridLayout(1, MIX_N + 1, 8, 0));   /* 4.0.1：自适应拉伸——窗口宽时列舒展、窄时收紧（各列≥最小宽） */
        chans.setOpaque(false);
        mixVus = new LevelMeter[MIX_N];
        for (int i = 0; i < MIX_N; i++) {
            final int idx = i;
            JPanel ch = new JPanel();
            mixChanPanels[idx] = ch;
            /* 通道条彩色背景：浅主题=轨道色浅化，深主题=轨道色暗化；2px 彩边框 = 专业调音台色块阵列 */
            Color cb = mixChanCols[mixChanColorIdx[idx]];
            Color chanBg = Theme.dark
                    ? new Color(cb.getRed() / 3, cb.getGreen() / 3, cb.getBlue() / 3)
                    : new Color(cb.getRed() + (255 - cb.getRed()) * 82 / 100,
                            cb.getGreen() + (255 - cb.getGreen()) * 82 / 100,
                            cb.getBlue() + (255 - cb.getBlue()) * 82 / 100);
            ch.setBackground(chanBg);
            ch.setBorder(BorderFactory.createCompoundBorder(
                    new RoundedLineBorder(cb, cb, 12, 2),
                    new EmptyBorder(6, 6, 6, 6)));
            ch.setLayout(new BoxLayout(ch, BoxLayout.Y_AXIS));
            JPanel head = new JPanel(new FlowLayout(FlowLayout.LEFT, 1, 0));   /* 4.0.1：头部紧凑排列，下拉框紧贴名字（钢琴 组A） */
            head.setOpaque(false);
            JLabel dot = new JLabel("●");
            dot.setForeground(mixChanCols[mixChanColorIdx[idx]]);
            dot.setFont(new Font("Microsoft YaHei", Font.BOLD, 9));
            /* 4.0 小2：推子自定义配色——点击色点循环换色 */
            dot.setToolTipText("点击换通道配色");
            dot.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            dot.addMouseListener(new java.awt.event.MouseAdapter() {
                @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                    mixChanColorIdx[idx] = (mixChanColorIdx[idx] + 1) % mixChanCols.length;
                    dot.setForeground(mixChanCols[mixChanColorIdx[idx]]);
                    refreshChanStyle(idx);
                    scheduleLiveMix();
                }
            });
            JLabel name = new JLabel(MIX_NAMES[i]);
            name.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));   /* 4.0.1：略小一号，窄列内与下拉框共存 */
            name.setForeground(C_TEXT);
            /* 4.0 小3：总线重命名——双击通道名改名 */
            final int nameIdx = i;
            name.addMouseListener(new java.awt.event.MouseAdapter() {
                @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (e.getClickCount() != 2) return;
                    String v = JOptionPane.showInputDialog(mixDialog, "通道名称：", MIX_NAMES[nameIdx]);
                    if (v == null || v.trim().isEmpty()) return;
                    MIX_NAMES[nameIdx] = v.trim();
                    ((JLabel) e.getComponent()).setText(MIX_NAMES[nameIdx]);
                    scheduleLiveMix();
                }
            });
            head.add(dot);
            head.add(name);   /* 4.0.1：FlowLayout 顺序排列，永不压缩 */
            /* 4.0 大2：总线矩阵——通道输出总线分配（主 / 编组A / 编组B） */
            final JComboBox<String> bus = new JComboBox<>(new String[]{"主", "组A", "组B"});
            bus.setPreferredSize(new Dimension(44, 20));   /* 4.0.1：下拉框加宽，和下面预设按钮对齐更协调 */
            bus.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
            bus.setToolTipText("输出总线：主总线 / 编组A / 编组B（编组总线可统一调音量）");
            bus.addActionListener(e -> scheduleLiveMix());
            mixBusCombos[idx] = bus;
            head.add(bus);
            head.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
            ch.add(head);
            /* 独奏 S / 静音 M（自绘按钮：Windows 系统样式在小按钮上文字会渲染成"....."） */
            final JToggleButton s = new SMButton("S");
            s.setToolTipText("独奏：只听这一轨");
            final JToggleButton m = new SMButton("M");
            m.setToolTipText("静音：不混入这一轨");
            s.addActionListener(e -> {
                if (s.isSelected()) m.setSelected(false);   /* 独奏优先，自动取消静音 */
                scheduleLiveMix();                          /* 实时预览：独奏立刻生效 */
            });
            m.addActionListener(e -> {
                if (m.isSelected()) s.setSelected(false);   /* 静音优先，自动取消独奏 */
                scheduleLiveMix();                          /* 实时预览：静音立刻生效 */
            });
            mixSoloBtns[i] = s;
            mixMuteBtns[i] = m;
            JPanel sm = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 2));
            sm.setOpaque(false);
            sm.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
            sm.add(s); sm.add(m);
            ch.add(sm);
            /* 电平表（3.0 组件库：绿黄红分段 + 峰值保持线） */
            mixVus[i] = new LevelMeter();
            mixVus[i].setPreferredSize(new Dimension(26, 44));
            mixVus[i].setMaximumSize(new Dimension(26, 44));
            mixVus[i].setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
            ch.add(mixVus[i]);
            /* 竖音量推子（3.0 专业渐变推子：拖拽/滚轮/双击复位 100%） */
            mixSliders[i] = new VFader();
            mixSliders[i].setValue(0.5);
            mixSliders[i].setDefaultValue(0.5);
            mixSliders[i].setPreferredSize(new Dimension(28, 74));
            mixSliders[i].setToolTipText("轨道音量：0-200%（双击复位 100%）");
            mixSliders[i].addChangeListener(e -> {
                mixValLabels[idx].setText((int) (mixSliders[idx].getValue() * 200) + "% · " + mixDbText(mixSliders[idx].getValue()));
                if (mixWave != null) mixWave.repaint();
                scheduleLiveMix();   /* 实时预览：松手防抖后自动重混 */
            });
            mixValLabels[i] = new JLabel("100% · 0.0dB", SwingConstants.CENTER);
            mixValLabels[i].setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
            mixValLabels[i].setPreferredSize(new Dimension(56, 14));
            mixValLabels[i].setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
            /* 声像 Pan（3.0 专业旋钮：垂直拖拽/滚轮/双击复位居中） */
            mixPans[i] = new Knob();
            mixPans[i].setValue(0.5);
            mixPans[i].setDefaultValue(0.5);
            mixPans[i].setPreferredSize(new Dimension(24, 24));
            mixPans[i].setToolTipText("声像：左 ← 中间 → 右（双击复位居中）");
            mixPans[i].addChangeListener(e -> {
                int v = (int) Math.round((mixPans[idx].getValue() - 0.5) * 200);
                mixPanLabels[idx].setText(v == 0 ? "中" : (v < 0 ? "L" + (-v) : "R" + v));
                scheduleLiveMix();   /* 实时预览 */
            });
            mixPanLabels[i] = new JLabel("中", SwingConstants.CENTER);
            mixPanLabels[i].setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            mixPanLabels[i].setPreferredSize(new Dimension(20, 14));
            /* 4.0.1：声像旋钮+"中"并排放在推子右侧（窄列内放得下，不再被底边裁掉） */
            JPanel faderRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 2, 0));
            faderRow.setOpaque(false);
            faderRow.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
            faderRow.add(mixSliders[i]);
            faderRow.add(mixPans[i]);
            faderRow.add(mixPanLabels[i]);
            ch.add(faderRow);
            ch.add(mixValLabels[i]);
            ch.setPreferredSize(new Dimension(86, 210));
            ch.setMinimumSize(new Dimension(80, 210));   /* 4.0.1：列宽自适应——窗口宽时 GridLayout 拉伸舒展，窄时收到 80 不再挤掉内容 */
            chans.add(ch);
        }
        /* MASTER 主控通道：红色主题 + 双 VU + 主音量推子 */
        JPanel mast = new JPanel();
        Color mred = new Color(0xF0, 0x6E, 0x6E);
        mast.setBackground(Theme.dark
                ? new Color(0x50, 0x22, 0x22)
                : new Color(0xFB, 0xE4, 0xE4));
        mast.setBorder(BorderFactory.createCompoundBorder(
                new RoundedLineBorder(mred, mred, 12, 2),
                new EmptyBorder(6, 6, 6, 6)));
        mast.setLayout(new BoxLayout(mast, BoxLayout.Y_AXIS));
        JPanel mhead = new JPanel(new BorderLayout(4, 0));
        mhead.setOpaque(false);
        JLabel mdot = new JLabel("●");
        mdot.setForeground(mred);
        mdot.setFont(new Font("Microsoft YaHei", Font.BOLD, 10));
        JLabel mname = new JLabel("MASTER");
        mname.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));   /* 4.0.1：略小一号防截断（MAST...） */
        mname.setForeground(C_TEXT);
        /* 4.0 小3：MASTER 总线重命名——双击改名 */
        mname.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2) return;
                String v = JOptionPane.showInputDialog(mixDialog, "主总线名称：", "MASTER");
                if (v == null || v.trim().isEmpty()) return;
                ((JLabel) e.getComponent()).setText(v.trim());
            }
        });
        mhead.add(mdot, BorderLayout.WEST);
        mhead.add(mname, BorderLayout.CENTER);
        /* 4.0 小4：MASTER 过载指示灯（绿=正常，红=过载闪烁） */
        mixClipLight = new JLabel("●");
        mixClipLight.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        mixClipLight.setForeground(new Color(0x3F, 0xC2, 0x7C));
        mixClipLight.setToolTipText("过载指示灯：主输出 ≥ -0.5dBFS 变红闪烁，并在下方记录告警");
        mhead.add(mixClipLight, BorderLayout.EAST);
        mhead.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        mast.add(mhead);
        /* 双声道电平表（L/R） */
        JPanel vuLR = new JPanel(new GridLayout(1, 2, 3, 0));
        vuLR.setOpaque(false);
        mixMasterVuL = new LevelMeter();
        mixMasterVuR = new LevelMeter();
        mixMasterVuL.setPreferredSize(new Dimension(22, 44));
        mixMasterVuL.setMaximumSize(new Dimension(22, 44));
        mixMasterVuR.setPreferredSize(new Dimension(22, 44));
        mixMasterVuR.setMaximumSize(new Dimension(22, 44));
        vuLR.add(mixMasterVuL);
        vuLR.add(mixMasterVuR);
        vuLR.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        mast.add(vuLR);
        /* 主音量竖推子（3.0 专业渐变推子） */
        mixMasterSlider = new VFader();
        mixMasterSlider.setValue(0.5);
        mixMasterSlider.setDefaultValue(0.5);
        mixMasterSlider.setPreferredSize(new Dimension(28, 74));
        mixMasterSlider.setToolTipText("MASTER 总输出音量：0-200%（双击复位 100%）");
        mixMasterSlider.addChangeListener(e -> {
            mixMasterLabel.setText((int) (mixMasterSlider.getValue() * 200) + "% · " + mixDbText(mixMasterSlider.getValue()));
            scheduleLiveMix();
        });
        mixMasterSlider.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        mast.add(mixMasterSlider);
        mixMasterLabel = new JLabel("100% · 0.0dB", SwingConstants.CENTER);
        mixMasterLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
        mixMasterLabel.setPreferredSize(new Dimension(66, 14));
        mixMasterLabel.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        mast.add(mixMasterLabel);
        JLabel panDummy = new JLabel("L R", SwingConstants.CENTER);
        panDummy.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        panDummy.setForeground(C_SUB);
        panDummy.setPreferredSize(new Dimension(40, 16));
        panDummy.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        mast.add(panDummy);
        mast.setPreferredSize(new Dimension(110, 210));   /* 4.0.1：MASTER 固定列宽（窄），高度与六轨一致 */
        mast.setMinimumSize(new Dimension(100, 210));   /* 4.0.1：自适应拉伸下限 */
        chans.add(mast);
        root.add(chans, BorderLayout.CENTER);
        /* V3：混音台内嵌 EQ 行（31.5Hz~16kHz 十段，与主界面音效台双向联动） */
        JPanel eqRowPanel = new JPanel(new BorderLayout(6, 2));
        JLabel eqLbl = new JLabel("EQ  ", SwingConstants.CENTER);
        eqLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        eqLbl.setForeground(C_TEXT);
        eqLbl.setPreferredSize(new Dimension(42, 26));
        JPanel eqBands = new JPanel(new GridLayout(1, 10, 5, 2));   /* 4.0.1：EQ 十段竖向推子，一排 */
        for (int i = 0; i < 10; i++) {
            final int band = i;
            JPanel one = new JPanel(new BorderLayout(2, 2));
            JSlider es = new JSlider(JSlider.VERTICAL, -12, 12, eqSliders[i] != null ? (eqSliders[i] != null ? eqSliders[i].getValue() : 0) : 0);
            es.setPreferredSize(new Dimension(24, 84));   /* 竖推子：窄高 */
            es.setMajorTickSpacing(12);
            es.setPaintTicks(true);
            es.setUI(new RoundSliderUI(es));   /* 4.0.1：EQ 滑块统一聆境绿（垂直轨道 + 绿色圆形滑块） */
            es.setToolTipText(EQ_NAMES[i] + "（与主界面联动）");
            es.addChangeListener(e -> {
                if (mixEqSyncing) return;
                mixEqSyncing = true;
                try {
                    int v = mixEqSliders[band].getValue();
                    mixEqValLabels[band].setText((v > 0 ? "+" : "") + v + "dB");
                    if (eqSliders[band] != null) eqSliders[band].setValue(v);  /* 主界面监听自动应用到引擎 */
                    else if (AudioEngine.AVAILABLE) AudioEngine.setEQ(band, Math.max(-12, Math.min(12, v + qualityEQ[band] + vocalChainEQ[band])));  /* 音效台没开也直接生效 */
                } finally {
                    mixEqSyncing = false;
                }
            });
            JLabel lab = new JLabel(EQ_NAMES[i], SwingConstants.CENTER);
            lab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            lab.setForeground(C_SUB);
            mixEqValLabels[i] = new JLabel("0dB", SwingConstants.CENTER);
            mixEqValLabels[i].setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            mixEqValLabels[i].setForeground(C_ACCENT);
            one.add(es, BorderLayout.CENTER);
            JPanel under = new JPanel(new FlowLayout(FlowLayout.CENTER, 3, 0));
            under.add(lab); under.add(mixEqValLabels[i]);
            one.add(under, BorderLayout.SOUTH);
            eqBands.add(one);
            mixEqSliders[i] = es;
        }
        eqRowPanel.add(eqLbl, BorderLayout.WEST);
        eqRowPanel.add(eqBands, BorderLayout.CENTER);
        /* 2.0 音效预设行：一键套用 10 段 EQ 曲线 + C 引擎音效联动（调音台内置音效预设）
         * 4.0.1：按钮固定紧凑尺寸（84×26）分两行左对齐，不再被网格拉宽出现大空白 */
        JPanel mixFxRow = new JPanel();
        mixFxRow.setLayout(new BoxLayout(mixFxRow, BoxLayout.Y_AXIS));
        JPanel fxLine1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 1));
        JPanel fxLine2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 1));
        fxLine1.setOpaque(false);
        fxLine2.setOpaque(false);
        mixFxRow.setOpaque(false);
        JLabel fxLbl = new JLabel("音效预设：");
        fxLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        fxLine1.add(fxLbl);   /* 4.0.1：标签放按钮行最左，不再单独一行居中 */
        int[] fxIdx = {1, 2, 3, 7, 8, 9, 10, 11, 12, 6};
        String[] fxNames = {"低音", "高音", "流行", "重低音", "环绕", "杜比", "DJ", "混响", "人声清晰", "平直"};
        for (int k = 0; k < fxIdx.length; k++) {
            final int idx = fxIdx[k];
            final String nm = fxNames[k];
            JButton b = new RoundedButton(nm, C_ACCENT);
            b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            b.setMargin(new Insets(2, 10, 2, 4));
            b.setHorizontalAlignment(SwingConstants.LEFT);   /* 4.0.1：按钮文字左对齐 */
            b.setPreferredSize(new Dimension(90, 26));
            b.setToolTipText("一键套用「" + nm + "」EQ 曲线" + (EQ_PRESET_EFFECTS[idx] != 0 ? "（联动音效引擎）" : ""));
            b.addActionListener(e -> {
                applyPreset(idx);
                statusLabel.setText("混音台音效预设：" + nm);
            });
            (k < 5 ? fxLine1 : fxLine2).add(b);
        }
        mixFxRow.add(fxLine1);
        mixFxRow.add(fxLine2);
        eqRowPanel.add(mixFxRow, BorderLayout.SOUTH);
        JPanel centerBox = new JPanel(new BorderLayout(0, 6));
        centerBox.add(chans, BorderLayout.CENTER);
        /* 4.0 大4：频谱监测面板（32 段实时频谱，主输出） */
        mixSpecPanel = new MixSpectrumPanel();
        mixSpecPanel.setPreferredSize(new Dimension(300, 34));
        JPanel specWrap = new JPanel(new BorderLayout(4, 0));
        specWrap.setOpaque(false);
        JLabel specL = new JLabel("频谱监测", SwingConstants.CENTER);
        specL.setFont(new Font("Microsoft YaHei", Font.BOLD, 10));
        specL.setForeground(C_SUB);
        specL.setPreferredSize(new Dimension(56, 20));
        specWrap.add(specL, BorderLayout.WEST);
        specWrap.add(mixSpecPanel, BorderLayout.CENTER);
        /* M4（v3.9）：立体声增强行（声场宽度 M/S + 声像全景 + 单声道兼容检查）——
         * 4.0.1：参数行全部移入「效果调音」独立窗口，主窗只留六轨分离调音；
         * 4.0.1：单列竖向排布（窄长窗，行内 FlowLayout 自动换行，不出现横向滚动） */
        mixLowerBox = new JPanel();
        mixLowerBox.setLayout(new BoxLayout(mixLowerBox, BoxLayout.Y_AXIS));
        mixLowerBox.add(buildStereoRow());
        mixLowerBox.add(buildDelayRow());
        mixLowerBox.add(buildCompressorRow());
        mixLowerBox.add(buildNoiseRow());
        mixLowerBox.add(buildMasterRow());
        root.add(centerBox, BorderLayout.CENTER);
        /* 预设行：一键预设 + 保存自定义（4.0.1：按钮等宽网格，与音效预设对齐） */
        JPanel presetRow = new JPanel(new BorderLayout(6, 0));
        presetRow.add(new JLabel("预设："), BorderLayout.WEST);
        JPanel presetBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        presetBtns.setOpaque(false);
        RoundedButton ktv = new RoundedButton("KTV 模式", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        ktv.setToolTipText("人声突出 + 混响，伴奏压低");
        ktv.addActionListener(e -> applyPreset(new int[]{150, 60, 80, 90, 90, 90}, new int[]{0, -30, -30, 30, 30, 30}, 45, 0, true));
        RoundedButton night = new RoundedButton("夜店模式", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        night.setToolTipText("鼓 + 贝斯拉满，低音轰炸");
        night.addActionListener(e -> applyPreset(new int[]{100, 160, 180, 110, 100, 90}, new int[]{0, 0, 0, 0, 0, 0}, 0, 0, false));
        RoundedButton quiet = new RoundedButton("安静伴奏", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        quiet.setToolTipText("人声几乎消失，适合写作业");
        quiet.addActionListener(e -> applyPreset(new int[]{25, 90, 100, 120, 110, 110}, new int[]{0, 0, 0, 0, 0, 0}, 0, 0, false));
        RoundedButton saveP = new RoundedButton("保存预设", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        saveP.setToolTipText("把当前音量/声像/混响/对拍存成自定义预设");
        saveP.addActionListener(e -> saveMixPreset());
        RoundedButton delP = new RoundedButton("删除预设", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        delP.setToolTipText("删除一个自定义预设（内置 KTV/夜店/安静伴奏不能删）");
        delP.addActionListener(e -> deleteMixPreset());
        ktv.setPreferredSize(new Dimension(90, 26));
        night.setPreferredSize(new Dimension(90, 26));
        quiet.setPreferredSize(new Dimension(90, 26));
        saveP.setPreferredSize(new Dimension(90, 26));
        delP.setPreferredSize(new Dimension(90, 26));
        ktv.setHorizontalAlignment(SwingConstants.LEFT);
        night.setHorizontalAlignment(SwingConstants.LEFT);
        quiet.setHorizontalAlignment(SwingConstants.LEFT);
        saveP.setHorizontalAlignment(SwingConstants.LEFT);
        delP.setHorizontalAlignment(SwingConstants.LEFT);
        presetBtns.add(ktv); presetBtns.add(night); presetBtns.add(quiet); presetBtns.add(saveP); presetBtns.add(delP);
        presetRow.add(presetBtns, BorderLayout.CENTER);
        /* 风格预设行（6 轨：人声/鼓/贝斯/旋律/吉他/钢琴；4.0.1：按钮等宽网格，与预设行对齐） */
        JPanel styleRow = new JPanel(new BorderLayout(6, 0));
        styleRow.add(new JLabel("风格："), BorderLayout.WEST);
        JPanel styleBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        styleBtns.setOpaque(false);
        RoundedButton cn = new RoundedButton("中国风", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        cn.setToolTipText("旋律+钢琴突出（古筝笛子清亮），鼓压低，带古风空间感");
        cn.addActionListener(e -> applyPreset(new int[]{110, 40, 60, 135, 90, 125}, new int[]{0, 0, 0, 15, -15, 10}, 30, 0, false));
        RoundedButton folk = new RoundedButton("民谣", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        folk.setToolTipText("吉他拉满 + 人声清晰（安和桥那种）");
        folk.addActionListener(e -> applyPreset(new int[]{110, 50, 70, 100, 165, 120}, new int[]{0, 0, 0, 0, -20, 15}, 35, 0, false));
        RoundedButton xue = new RoundedButton("薛之谦", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        xue.setToolTipText("钢琴 175% + 人声主打（薛式情歌）");
        xue.addActionListener(e -> applyPreset(new int[]{120, 40, 70, 110, 60, 175}, new int[]{0, 0, 0, 0, -10, 0}, 40, 0, false));
        RoundedButton zhou = new RoundedButton("周杰伦", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        zhou.setToolTipText("人声+旋律+钢琴，鼓适中（周式旋律）");
        zhou.addActionListener(e -> applyPreset(new int[]{115, 60, 70, 125, 80, 140}, new int[]{0, 0, 0, 10, -10, 5}, 30, 0, false));
        RoundedButton rap = new RoundedButton("说唱", C_ACCENT);   /* 4.0.1：聆境绿圆角 */
        rap.setToolTipText("人声+鼓+贝斯，旋律压低");
        rap.addActionListener(e -> applyPreset(new int[]{130, 140, 160, 60, 50, 60}, new int[]{0, 0, 0, 0, 0, 0}, 0, 0, false));
        cn.setPreferredSize(new Dimension(90, 26));
        folk.setPreferredSize(new Dimension(90, 26));
        xue.setPreferredSize(new Dimension(90, 26));
        zhou.setPreferredSize(new Dimension(90, 26));
        rap.setPreferredSize(new Dimension(90, 26));
        cn.setHorizontalAlignment(SwingConstants.LEFT);
        folk.setHorizontalAlignment(SwingConstants.LEFT);
        xue.setHorizontalAlignment(SwingConstants.LEFT);
        zhou.setHorizontalAlignment(SwingConstants.LEFT);
        rap.setHorizontalAlignment(SwingConstants.LEFT);
        styleBtns.add(cn); styleBtns.add(folk); styleBtns.add(xue); styleBtns.add(zhou); styleBtns.add(rap);
        styleRow.add(styleBtns, BorderLayout.CENTER);
        mixPresetPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        mixPresetPanel.setOpaque(false);
        JPanel presets = new JPanel(new BorderLayout(0, 4));
        presets.add(presetRow, BorderLayout.NORTH);
        presets.add(styleRow, BorderLayout.CENTER);
        presets.add(mixPresetPanel, BorderLayout.SOUTH);
        /* 4.0.1：EQ + 预设/风格 移入「专业调音台」窗口底部（频谱监测下方），效果窗不再超长 */
        JPanel specArea = new JPanel();
        specArea.setLayout(new BoxLayout(specArea, BoxLayout.Y_AXIS));
        specArea.add(specWrap);
        specArea.add(eqRowPanel);
        specArea.add(presets);
        centerBox.add(specArea, BorderLayout.SOUTH);
        /* 4.0.1：全部 100% / 关闭 已移入「效果调音」窗口；单曲循环按钮已删除（进混音台自动单曲循环） */
        /* 效果行：人声混响 + 对拍微调 + 响度先统一 */
        JPanel fxRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));
        JLabel rv = new JLabel("人声混响");
        mixReverbSlider = new JSlider(0, 100, 0);
        mixReverbSlider.setToolTipText("给人声加 KTV 混响，0=关闭");
        mixReverbSlider.setPreferredSize(new Dimension(22, 58)); mixReverbSlider.setOrientation(JSlider.VERTICAL); mixReverbSlider.setUI(new RoundSliderUI(mixReverbSlider)); /* old: new Dimension(110, 22)) */;
        mixReverbSlider.addChangeListener(e -> scheduleLiveMix());
        JLabel dl = new JLabel("对拍");
        mixDelaySlider = new JSlider(-300, 300, 0);
        mixDelaySlider.setToolTipText("人声整体提前/延迟（毫秒），修对不上拍的歌");
        mixDelaySlider.setPreferredSize(new Dimension(22, 58)); mixDelaySlider.setOrientation(JSlider.VERTICAL); mixDelaySlider.setUI(new RoundSliderUI(mixDelaySlider)); /* old: new Dimension(150, 22)) */;
        mixDelaySlider.addChangeListener(e -> scheduleLiveMix());
        mixLoudToggle = new JToggleButton("响度先统一");
        mixLoudToggle.setToolTipText("先测各轨响度并拉齐（-14 LUFS）再混音，避免某轨突然炸耳朵");
        mixLoudToggle.addActionListener(e -> { mixLoudOn = mixLoudToggle.isSelected(); scheduleLiveMix(); });
        mixLiveToggle = new JToggleButton("实时预览", true);
        mixLiveToggle.setToolTipText("拖动滑杆松手后自动重新混音并续播当前位置（约 1 秒听到效果）");
        mixLiveToggle.addActionListener(e -> { if (mixLiveToggle.isSelected()) scheduleLiveMix(); });
        mixLiveTimer = new javax.swing.Timer(800, e -> doLiveMix());
        mixLiveTimer.setRepeats(false);
        fxRow.add(rv); fxRow.add(mixReverbSlider);
        fxRow.add(dl); fxRow.add(mixDelaySlider);
        /* 4.0.1：变调竖推子 —— 与全局变调联动（跨歌保留，复用 karaTranspose 管道） */
        JLabel tpLbl = new JLabel("变调");
        tpLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        JSlider mixTransposeSlider = new JSlider(-12, 12, ktvTranspose);
        mixTransposeSlider.setToolTipText("全局变调 ±12 半音（跨歌保留，与主界面变调联动）");
        mixTransposeSlider.setPreferredSize(new Dimension(22, 58));
        mixTransposeSlider.setOrientation(JSlider.VERTICAL);
        mixTransposeSlider.setUI(new RoundSliderUI(mixTransposeSlider));
        mixTransposeSlider.addChangeListener(e -> {
            if (mixTransposeSlider.getValueIsAdjusting()) return;   /* 拖动中不触发，松手应用 */
            int v = mixTransposeSlider.getValue();
            Song cur = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
            if (cur != null) {
                karaTranspose(cur, v);
                statusLabel.setText("混音台变调：" + (v > 0 ? "+" : "") + v + " 半音");
            }
        });
        fxRow.add(tpLbl); fxRow.add(mixTransposeSlider);
        fxRow.add(mixLoudToggle);
        fxRow.add(mixLiveToggle);
        /* 底部区域：效果行 + 过载告警行 + 按钮（垂直排布）——4.0.1 移入效果调音窗；
         * 4.0.1：预设/风格区已移入专业调音台窗口 */
        mixSouthBox = new JPanel(new BorderLayout(0, 4));
        /* 4.0 小4：过载告警记录行 */
        JPanel fxBox = new JPanel();
        fxBox.setLayout(new BoxLayout(fxBox, BoxLayout.Y_AXIS));
        fxBox.add(fxRow);
        /* 4.0 大1：效果器链 2.0（失真 → 滤波 → 相位反转） */
        JPanel fxChainRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        fxChainRow.setOpaque(false);
        JLabel fxChainLbl = new JLabel("效果器链 2.0：");
        fxChainLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        fxChainRow.add(fxChainLbl);
        fxChainRow.add(new JLabel("失真"));
        mixFxDrive = new JSlider(0, 100, 0);
        mixFxDrive.setPreferredSize(new Dimension(22, 58)); mixFxDrive.setOrientation(JSlider.VERTICAL); mixFxDrive.setUI(new RoundSliderUI(mixFxDrive)); /* old: new Dimension(90, 20)) */;
        mixFxDrive.setToolTipText("失真 Drive（tanh 软饱和），0=关");
        mixFxDrive.addChangeListener(e -> { mixFxOn = fxChainEnabled(); scheduleLiveMix(); });
        fxChainRow.add(mixFxDrive);
        fxChainRow.add(new JLabel("滤波"));
        mixFxFilter = new JComboBox<>(new String[]{"关", "低通", "高通"});
        mixFxFilter.setPreferredSize(new Dimension(70, 24));
        mixFxFilter.addActionListener(e -> { mixFxOn = fxChainEnabled(); scheduleLiveMix(); });
        fxChainRow.add(mixFxFilter);
        mixFxCutoff = new JSlider(100, 10000, 2000);
        mixFxCutoff.setPreferredSize(new Dimension(22, 58)); mixFxCutoff.setOrientation(JSlider.VERTICAL); mixFxCutoff.setUI(new RoundSliderUI(mixFxCutoff)); /* old: new Dimension(90, 20)) */;
        mixFxCutoff.setToolTipText("滤波截止频率 Hz（低通去掉高频 / 高通去掉低频）");
        mixFxCutoff.addChangeListener(e -> { mixFxOn = fxChainEnabled(); scheduleLiveMix(); });
        fxChainRow.add(mixFxCutoff);
        mixFxPhase = new JToggleButton("相位反转", false);
        mixFxPhase.setToolTipText("左声道相位翻转（反相/拓宽听感）");
        mixFxPhase.addActionListener(e -> { mixFxOn = fxChainEnabled(); scheduleLiveMix(); });
        fxChainRow.add(mixFxPhase);
        JLabel fxChainSeq = new JLabel("　顺序：失真 → 滤波 → 相位反转");
        fxChainSeq.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        fxChainSeq.setForeground(C_SUB);
        fxChainRow.add(fxChainSeq);
        fxBox.add(fxChainRow);
        /* 4.0 大6：侧链压缩系统（ducking：触发轨一响 → 整体自动压低） */
        JPanel scRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        scRow.setOpaque(false);
        JLabel scLbl = new JLabel("侧链压缩：");
        scLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        scRow.add(scLbl);
        scRow.add(new JLabel("触发轨"));
        mixScTrigger = new JComboBox<>(new String[]{"关", "人声", "鼓", "贝斯", "旋律", "吉他", "钢琴"});
        mixScTrigger.setPreferredSize(new Dimension(76, 24));
        mixScTrigger.addActionListener(e -> { mixScOn = mixScTrigger.getSelectedIndex() > 0; scheduleLiveMix(); });
        scRow.add(mixScTrigger);
        scRow.add(new JLabel("阈值"));
        mixScThresh = new JSlider(-40, -10, -24);
        mixScThresh.setPreferredSize(new Dimension(22, 58)); mixScThresh.setOrientation(JSlider.VERTICAL); mixScThresh.setUI(new RoundSliderUI(mixScThresh)); /* old: new Dimension(80, 20)) */;
        mixScThresh.setToolTipText("触发轨包络超过该 dB 开始压缩（越负越灵敏）");
        mixScThresh.addChangeListener(e -> scheduleLiveMix());
        scRow.add(mixScThresh);
        scRow.add(new JLabel("启动"));
        mixScAtt = new JSlider(5, 200, 30);
        mixScAtt.setPreferredSize(new Dimension(22, 58)); mixScAtt.setOrientation(JSlider.VERTICAL); mixScAtt.setUI(new RoundSliderUI(mixScAtt)); /* old: new Dimension(70, 20)) */;
        mixScAtt.setToolTipText("启动时间 ms（压下来的速度）");
        mixScAtt.addChangeListener(e -> scheduleLiveMix());
        scRow.add(mixScAtt);
        scRow.add(new JLabel("释放"));
        mixScRel = new JSlider(50, 1000, 300);
        mixScRel.setPreferredSize(new Dimension(22, 58)); mixScRel.setOrientation(JSlider.VERTICAL); mixScRel.setUI(new RoundSliderUI(mixScRel)); /* old: new Dimension(80, 20)) */;
        mixScRel.setToolTipText("释放时间 ms（恢复速度）");
        mixScRel.addChangeListener(e -> scheduleLiveMix());
        scRow.add(mixScRel);
        scRow.add(new JLabel("深度"));
        mixScDepth = new JSlider(0, 100, 70);
        mixScDepth.setPreferredSize(new Dimension(22, 58)); mixScDepth.setOrientation(JSlider.VERTICAL); mixScDepth.setUI(new RoundSliderUI(mixScDepth)); /* old: new Dimension(70, 20)) */;
        mixScDepth.setToolTipText("压缩深度 0-100%（70=伴奏自动让位 7 成）");
        mixScDepth.addChangeListener(e -> scheduleLiveMix());
        scRow.add(mixScDepth);
        JLabel scTip = new JLabel("　触发轨一响→整体自动压低（人声出现、伴奏让位的专业 ducking）");
        scTip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        scTip.setForeground(C_SUB);
        scRow.add(scTip);
        fxBox.add(scRow);
        /* 4.0 大2：编组总线行（组A/组B 独立推子 + 电平） */
        JPanel busRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 3));
        busRow.setOpaque(false);
        JLabel busL = new JLabel("编组总线：");
        busL.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        busRow.add(busL);
        busRow.add(new JLabel("组A"));
        mixBusAVol = new VFader();
        mixBusAVol.setValue(0.5);
        mixBusAVol.setDefaultValue(0.5);
        mixBusAVol.setPreferredSize(new Dimension(20, 38));
        mixBusAVol.setToolTipText("编组A 总线音量 0-200%（所有分配到组A的轨道统一控制）");
        mixBusAVol.addChangeListener(e -> {
            mixBusAVolL.setText((int) (mixBusAVol.getValue() * 200) + "%");
            scheduleLiveMix();
        });
        busRow.add(mixBusAVol);
        mixBusAVolL = new JLabel("100%");
        mixBusAVolL.setFont(new Font("Consolas", Font.PLAIN, 9));
        mixBusAVolL.setForeground(C_SUB);
        busRow.add(mixBusAVolL);
        mixBusAMeter = new LevelMeter();
        mixBusAMeter.setPreferredSize(new Dimension(10, 38));
        mixBusAMeter.setMaximumSize(new Dimension(10, 38));
        busRow.add(mixBusAMeter);
        busRow.add(new JLabel("　组B"));
        mixBusBVol = new VFader();
        mixBusBVol.setValue(0.5);
        mixBusBVol.setDefaultValue(0.5);
        mixBusBVol.setPreferredSize(new Dimension(20, 38));
        mixBusBVol.setToolTipText("编组B 总线音量 0-200%");
        mixBusBVol.addChangeListener(e -> {
            mixBusBVolL.setText((int) (mixBusBVol.getValue() * 200) + "%");
            scheduleLiveMix();
        });
        busRow.add(mixBusBVol);
        mixBusBVolL = new JLabel("100%");
        mixBusBVolL.setFont(new Font("Consolas", Font.PLAIN, 9));
        mixBusBVolL.setForeground(C_SUB);
        busRow.add(mixBusBVolL);
        mixBusBMeter = new LevelMeter();
        mixBusBMeter.setPreferredSize(new Dimension(10, 38));
        mixBusBMeter.setMaximumSize(new Dimension(10, 38));
        busRow.add(mixBusBMeter);
        JLabel busTip = new JLabel("　把轨道下拉分配成 组A/组B，编组总线统一调音量（专业调音台编组混音）");
        busTip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        busTip.setForeground(C_SUB);
        busRow.add(busTip);
        fxBox.add(busRow);
        JPanel clipRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 1));
        clipRow.setOpaque(false);
        mixClipStatus = new JLabel("过载告警：0 次");
        mixClipStatus.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixClipStatus.setForeground(C_SUB);
        clipRow.add(mixClipStatus);
        JButton clipClear = new JButton("清空");
        clipClear.setMargin(new Insets(1, 8, 1, 8));
        clipClear.setToolTipText("清空过载告警记录");
        clipClear.addActionListener(e -> { mixClipCount = 0; mixClipLast = 0; mixClipStatus.setText("过载告警：0 次"); });
        clipRow.add(clipClear);
        fxBox.add(clipRow);
        mixSouthBox.add(fxBox, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));   /* 4.0.1：底部功能按钮左对齐 */
        JButton apply = new RoundedButton("应用混音并播放", C_ACCENT);
        apply.setMargin(new Insets(4, 14, 4, 14));
        apply.addActionListener(e -> applyMix());
        JButton exMp3 = new RoundedButton("导出 MP3", C_ACCENT);
        exMp3.setMargin(new Insets(4, 14, 4, 14));
        exMp3.setToolTipText("按当前设置混音，导出成 MP3 320k 并加入歌单");
        exMp3.addActionListener(e -> exportRemix(true));
        JButton exFlac = new RoundedButton("导出 FLAC", C_ACCENT);
        exFlac.setMargin(new Insets(4, 14, 4, 14));
        exFlac.setToolTipText("按当前设置混音，导出成 FLAC 无损并加入歌单");
        exFlac.addActionListener(e -> exportRemix(false));
        JButton exStems = new RoundedButton("导出分轨", C_ACCENT);
        exStems.setMargin(new Insets(4, 14, 4, 14));
        exStems.setToolTipText("把人声/鼓/贝斯/旋律/吉他/钢琴 六轨单独导出 WAV（专业混音协作用）");
        exStems.addActionListener(e -> exportStems(false));
        JButton exStemsMix = new RoundedButton("按混音导出", C_ACCENT);
        exStemsMix.setMargin(new Insets(4, 14, 4, 14));
        exStemsMix.setToolTipText("4.0：按当前各轨音量/声像/独奏/静音设置，分别导出 6 轨 WAV（含效果后的音量比例）");
        exStemsMix.addActionListener(e -> exportStems(true));
        /* 4.0 引擎大2：DSP 管线框架——可视化效果器链节点 */
        JButton dspBtn = new RoundedButton("DSP管线", Theme.col(0x17171B, 0x0D0D10));
        dspBtn.setMargin(new Insets(4, 14, 4, 14));
        dspBtn.setToolTipText("4.0 引擎大2：模块化 DSP 管线框架——实时查看 7 段效果链节点与启用状态（答辩演示引擎重构）");
        dspBtn.addActionListener(e -> openDspPipelineDialog());
        btns.add(dspBtn);
        /* 4.0.1：全部 100% / 关闭 从分离调音窗移回效果窗；单曲循环已删除（进混音台自动循环） */
        JButton resetAll = new RoundedButton("全部 100%", C_PANEL2);
        resetAll.setMargin(new Insets(4, 14, 4, 14));
        resetAll.addActionListener(e -> applyPreset(new int[]{100, 100, 100, 100, 100, 100}, new int[]{0, 0, 0, 0, 0, 0}, 0, 0, false));
        JButton closeMixB = new RoundedButton("关闭", C_ACCENT);
        closeMixB.setMargin(new Insets(4, 14, 4, 14));
        closeMixB.addActionListener(e -> closeMixDialog());
        btns.add(resetAll); btns.add(closeMixB);
        btns.add(apply); btns.add(exMp3); btns.add(exFlac); btns.add(exStems); btns.add(exStemsMix);
        mixSouthBox.add(btns, BorderLayout.SOUTH);
        /* 4.0.1：参数区（southBox）不再挂主窗，由「效果调音」窗口承载 */
        mixDialog.setContentPane(root);
        loadMixPresets();
        refreshPresetButtons();
        mixDialog.pack();
        /* 默认紧凑窗口：内容过大时封顶 900x860（含 EQ/预设区，可拖动调大） */
        int mw = Math.min(900, Math.max(820, mixDialog.getWidth()));
        int mh = Math.min(860, Math.max(780, mixDialog.getHeight()));
        mixDialog.setSize(mw, mh);
        mixDialog.setMinimumSize(new Dimension(800, 720));
        mixDialog.setLocationRelativeTo(frame);
        restoreMixWindowState();   /* 3.1：有记忆则覆盖默认位置/尺寸 */
        mixDialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosing(java.awt.event.WindowEvent e) { saveMixWindowState(); }
            @Override public void windowClosed(java.awt.event.WindowEvent e) { exitMixLoop(); }
        });
        /* 2.0 VU 电平表刷新：对话框可见时每 120ms 用频谱峰值驱动（真实输出电平） */
        javax.swing.Timer vuTimer = new javax.swing.Timer(120, e -> refreshMixVu());
        vuTimer.start();
    }

    /** 4.0.1：混音台·效果调音窗 —— 参数全部独立成窗（与六轨分离调音窗并存，互不挤压） */
    private void buildMixFxDialog() {
        try {
            mixFxDialog = new javax.swing.JFrame("混音台 3.0 — 效果调音");
        mixFxDialog.setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
        mixFxDialog.setType(java.awt.Window.Type.UTILITY);
        /* 4.0.1：整体单列竖向排布（窄长窗），整个内容放进滚动区；
         * 横向滚动条禁用（行内 FlowLayout 自动换行，绝不出现左右滑） */
        JPanel fxContent = new JPanel();
        fxContent.setLayout(new BoxLayout(fxContent, BoxLayout.Y_AXIS));
        /* 4.0.1：BoxLayout 容器的 maximumSize 高默认无限 → 外层 BoxLayout 把整块拉满、内部行均分大空隙；
         * mixLowerBox / mixSouthBox 都限死高度 = 实际内容高度，控件紧凑排列 */
        mixLowerBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, mixLowerBox.getPreferredSize().height));
        fxContent.add(mixLowerBox);
        fxContent.add(Box.createVerticalStrut(8));
        mixSouthBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, mixSouthBox.getPreferredSize().height));
        fxContent.add(mixSouthBox);
        JScrollPane fxScroll = new JScrollPane(fxContent);
        fxScroll.setBorder(null);
        fxScroll.getViewport().setOpaque(false);
        fxScroll.setOpaque(false);
        fxScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        attachFastWheel(fxScroll);
        JPanel root2 = new JPanel(new BorderLayout());
        root2.setBorder(new EmptyBorder(12, 14, 12, 14));
        root2.add(fxScroll, BorderLayout.CENTER);
        mixFxDialog.setContentPane(root2);
        mixFxDialog.pack();
        /* 4.0.1：用户验收定版 —— 效果窗 1250 宽 × 620-660 高（滑块垂直化 58px 行高增加，扁宽铺开无空白） */
        int fw = Math.min(1250, Math.max(1180, mixFxDialog.getWidth()));
        int fh = Math.min(660, Math.max(620, mixFxDialog.getHeight()));
        mixFxDialog.setSize(fw, fh);
        mixFxDialog.setMinimumSize(new Dimension(1100, 540));
        mixFxDialog.setLocationRelativeTo(frame);   /* 无记忆时默认居中 */
        restoreMixFxWindowState();   /* 4.0.1：有记忆则还原用户上次拉伸的位置/尺寸（覆盖默认居中） */
        mixFxDialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosing(java.awt.event.WindowEvent e) {
                saveMixFxWindowState();   /* 4.0.1：关闭时记忆用户摆放 */
                exitMixLoop();
            }
        });
        } catch (Throwable t) { System.err.println("[混音台] 效果窗构建异常: " + t); }
    }

    /** 4.0.1：记忆效果调音窗位置/尺寸（用户手动拉伸/移动一次后，下次打开自动还原） */
    private void saveMixFxWindowState() {
        if (mixFxDialog == null || !mixFxDialog.isShowing()) return;
        try {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("x", mixFxDialog.getX());
            o.addProperty("y", mixFxDialog.getY());
            o.addProperty("w", mixFxDialog.getWidth());
            o.addProperty("h", mixFxDialog.getHeight());
            java.nio.file.Files.write(new java.io.File(MIX_FX_WINDOW_FILE).toPath(),
                    o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    /** 4.0.1：恢复效果调音窗状态（越界/过小时 clamp 回屏幕可见范围） */
    private void restoreMixFxWindowState() {
        try {
            java.io.File f = new java.io.File(MIX_FX_WINDOW_FILE);
            if (!f.exists() || mixFxDialog == null) return;
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8)).getAsJsonObject();
            int x = o.get("x").getAsInt(), y = o.get("y").getAsInt();
            int w = Math.max(680, o.get("w").getAsInt());
            int h = Math.max(480, o.get("h").getAsInt());
            java.awt.Rectangle sb = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            w = Math.min(w, sb.width); h = Math.min(h, sb.height);
            x = Math.max(sb.x, Math.min(x, sb.x + sb.width - w));
            y = Math.max(sb.y, Math.min(y, sb.y + sb.height - h));
            mixFxDialog.setBounds(x, y, w, h);
        } catch (Exception ignored) {}
    }

    /** M4（v3.9）：立体声增强行 —— 声场宽度（M/S）+ 声像全景 + 单声道兼容检查 */
    private JPanel buildStereoRow() {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row.setOpaque(false);
        JLabel stLbl = new JLabel("立体声  ");
        stLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        stLbl.setForeground(C_TEXT);
        row.add(stLbl);
        mixWidthLab = new JLabel("宽度 100%", SwingConstants.CENTER);
        mixWidthLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixWidthLab.setForeground(C_SUB);
        mixWidthSlider = new JSlider(0, 200, 100);
        mixWidthSlider.setPreferredSize(new Dimension(22, 58)); mixWidthSlider.setOrientation(JSlider.VERTICAL); mixWidthSlider.setUI(new RoundSliderUI(mixWidthSlider)); /* old: new Dimension(120, 20)) */;
        mixWidthSlider.setToolTipText("M/S 声场宽度：0%=单声道兼容最佳，100%=原始，200%=明显展宽（实时预览生效）");
        mixWidthSlider.addChangeListener(e -> {
            mixWidthLab.setText("宽度 " + mixWidthSlider.getValue() + "%");
            scheduleLiveMix();
        });
        row.add(mixWidthSlider);
        row.add(mixWidthLab);
        mixPanLab = new JLabel("全景 中", SwingConstants.CENTER);
        mixPanLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixPanLab.setForeground(C_SUB);
        mixPanSlider = new JSlider(-100, 100, 0);
        mixPanSlider.setPreferredSize(new Dimension(120, 20));
        mixPanSlider.setToolTipText("声像全景：整体声音在左右声道间偏移（实时预览生效）");
        mixPanSlider.addChangeListener(e -> {
            int v = mixPanSlider.getValue();
            mixPanLab.setText(v == 0 ? "全景 中" : (v < 0 ? "全景 L" + (-v) : "全景 R" + v));
            scheduleLiveMix();
        });
        row.add(mixPanSlider);
        row.add(mixPanLab);
        JButton mono = new JButton("单声道检查");
        mono.setToolTipText("分析当前混音 L/R 相关性，评估下混单声道（手机外放/收音机）时的相位抵消风险");
        mono.addActionListener(e -> checkMonoCompat());
        row.add(mono);
        return row;
    }

    /** M3（v3.10）：节奏延迟行 —— BPM 同步时值 + 反馈 + 干湿比（混合>0 即生效） */
    private JPanel buildDelayRow() {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row.setOpaque(false);
        JLabel dlLbl = new JLabel("节奏延迟  ");
        dlLbl.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        dlLbl.setForeground(C_TEXT);
        row.add(dlLbl);
        mixDelayBpmLabel = new JLabel("BPM --");
        mixDelayBpmLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixDelayBpmLabel.setForeground(C_ACCENT);
        Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        Double mb = (cs != null) ? bpmCache.get(cs.path) : null;
        mixDelayBpmLabel.setText((mb == null || mb <= 0) ? "BPM 120(默认)" : "BPM " + Math.round(mb));
        row.add(mixDelayBpmLabel);
        String[] notes = {"1/4 拍", "1/8 拍", "1/16 拍", "1/32 拍", "附点 1/8", "附点 1/16"};
        mixDelayNote = new JComboBox<>(notes);
        mixDelayNote.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixDelayNote.setPreferredSize(new Dimension(92, 24));
        mixDelayNote.setToolTipText("按当前歌曲 BPM 同步的延迟时值（无 BPM 时按 120 计算）");
        mixDelayNote.addActionListener(e -> scheduleLiveMix());
        row.add(mixDelayNote);
        JLabel fbL = new JLabel("反馈");
        fbL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        fbL.setForeground(C_SUB);
        row.add(fbL);
        final JLabel fbV = new JLabel("40%", SwingConstants.CENTER);
        fbV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        fbV.setForeground(C_SUB);
        mixDelayFbSlider = new JSlider(0, 90, 40);
        mixDelayFbSlider.setPreferredSize(new Dimension(22, 58)); mixDelayFbSlider.setOrientation(JSlider.VERTICAL); mixDelayFbSlider.setUI(new RoundSliderUI(mixDelayFbSlider)); /* old: new Dimension(100, 20)) */;
        mixDelayFbSlider.setToolTipText("反馈量：回声重复次数（越大尾巴越长）");
        mixDelayFbSlider.addChangeListener(e -> {
            fbV.setText(mixDelayFbSlider.getValue() + "%");
            scheduleLiveMix();
        });
        row.add(mixDelayFbSlider);
        row.add(fbV);
        JLabel mxL = new JLabel("混合");
        mxL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mxL.setForeground(C_SUB);
        row.add(mxL);
        final JLabel mxV = new JLabel("30%", SwingConstants.CENTER);
        mxV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mxV.setForeground(C_SUB);
        mixDelayMixSlider = new JSlider(0, 100, 30);
        mixDelayMixSlider.setPreferredSize(new Dimension(22, 58)); mixDelayMixSlider.setOrientation(JSlider.VERTICAL); mixDelayMixSlider.setUI(new RoundSliderUI(mixDelayMixSlider)); /* old: new Dimension(100, 20)) */;
        mixDelayMixSlider.setToolTipText("干湿比：0%=关闭延迟，100%=纯回声（建议 20-40% 最自然）");
        mixDelayMixSlider.addChangeListener(e -> {
            mxV.setText(mixDelayMixSlider.getValue() + "%");
            scheduleLiveMix();
        });
        row.add(mixDelayMixSlider);
        row.add(mxV);
        return row;
    }

    /** M5（v3.12 攒批期内）：母带链行 —— 目标响度 + 强度（EQ/压缩/限幅一键链）+ LUFS 显示 */
    private JPanel buildMasterRow() {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row.setOpaque(false);
        mixMasterToggle = new JToggleButton("母带 关");
        mixMasterToggle.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixMasterToggle.setPreferredSize(new Dimension(76, 24));
        mixMasterToggle.addActionListener(e -> {
            mixMasterToggle.setText(mixMasterToggle.isSelected() ? "母带 开" : "母带 关");
            scheduleLiveMix();
        });
        row.add(mixMasterToggle);
        JLabel tl = new JLabel("目标响度");
        tl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        tl.setForeground(C_SUB);
        row.add(tl);
        mixMasterTarget = new JComboBox<>(new String[]{"-16 LUFS 安静", "-14 LUFS 标准", "-12 LUFS 响亮", "-9 LUFS 极响"});
        mixMasterTarget.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixMasterTarget.setPreferredSize(new Dimension(128, 24));
        mixMasterTarget.setToolTipText("母带目标响度：-14 对标流媒体平台（推荐），-12 更响亮适合现场演示");
        mixMasterTarget.addActionListener(e -> scheduleLiveMix());
        row.add(mixMasterTarget);
        JLabel sl = new JLabel("强度");
        sl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        sl.setForeground(C_SUB);
        row.add(sl);
        mixMasterStrength = new JComboBox<>(new String[]{"轻柔 2:1", "标准 4:1", "强力 8:1"});
        mixMasterStrength.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixMasterStrength.setPreferredSize(new Dimension(96, 24));
        mixMasterStrength.setToolTipText("压缩强度：轻柔保留动态，标准均衡，强力收紧适合电子/摇滚");
        mixMasterStrength.addActionListener(e -> scheduleLiveMix());
        row.add(mixMasterStrength);
        mixMasterLufsLabel = new JLabel("LUFS --");
        mixMasterLufsLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixMasterLufsLabel.setForeground(C_ACCENT);
        mixMasterLufsLabel.setToolTipText("处理前后集成响度（ITU-R BS.1770）");
        row.add(mixMasterLufsLabel);
        return row;
    }

    /** M2（v3.10 攒批期内）：智能降噪行 —— 噪声门 / 智能去噪 + 阈值/深度滑块 + 开关 */
    private JPanel buildNoiseRow() {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row.setOpaque(false);
        mixNoiseToggle = new JToggleButton("降噪 关");
        mixNoiseToggle.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixNoiseToggle.setPreferredSize(new Dimension(76, 24));
        mixNoiseToggle.addActionListener(e -> {
            mixNoiseToggle.setText(mixNoiseToggle.isSelected() ? "降噪 开" : "降噪 关");
            scheduleLiveMix();
        });
        row.add(mixNoiseToggle);
        mixNoiseMode = new JComboBox<>(new String[]{"噪声门", "智能去噪"});
        mixNoiseMode.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixNoiseMode.setPreferredSize(new Dimension(92, 24));
        mixNoiseMode.setToolTipText("噪声门：静音间隙/底噪直接压掉；智能去噪：自动估计底噪谱并频谱减法消除");
        mixNoiseMode.addActionListener(e -> scheduleLiveMix());
        row.add(mixNoiseMode);
        JLabel thL = new JLabel("阈值");
        thL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        thL.setForeground(C_SUB);
        row.add(thL);
        final JLabel thV = new JLabel("-55dB", SwingConstants.CENTER);
        thV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        thV.setForeground(C_SUB);
        mixNoiseThSlider = new JSlider(-90, -30, -55);
        mixNoiseThSlider.setPreferredSize(new Dimension(22, 58)); mixNoiseThSlider.setOrientation(JSlider.VERTICAL); mixNoiseThSlider.setUI(new RoundSliderUI(mixNoiseThSlider)); /* old: new Dimension(90, 20)) */;
        mixNoiseThSlider.setToolTipText("噪声门：门限电平；智能去噪：底噪灵敏度（越低越激进）");
        mixNoiseThSlider.addChangeListener(e -> {
            thV.setText(mixNoiseThSlider.getValue() + "dB");
            scheduleLiveMix();
        });
        row.add(mixNoiseThSlider);
        row.add(thV);
        JLabel dpL = new JLabel("深度");
        dpL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        dpL.setForeground(C_SUB);
        row.add(dpL);
        final JLabel dpV = new JLabel("40%", SwingConstants.CENTER);
        dpV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        dpV.setForeground(C_SUB);
        mixNoiseDepthSlider = new JSlider(0, 100, 40);
        mixNoiseDepthSlider.setPreferredSize(new Dimension(22, 58)); mixNoiseDepthSlider.setOrientation(JSlider.VERTICAL); mixNoiseDepthSlider.setUI(new RoundSliderUI(mixNoiseDepthSlider)); /* old: new Dimension(90, 20)) */;
        mixNoiseDepthSlider.setToolTipText("噪声门：衰减深度；智能去噪：谱减强度（越大降得越干净，过大可能失真）");
        mixNoiseDepthSlider.addChangeListener(e -> {
            dpV.setText(mixNoiseDepthSlider.getValue() + "%");
            scheduleLiveMix();
        });
        row.add(mixNoiseDepthSlider);
        row.add(dpV);
        return row;
    }

    /** M1（v3.10 攒批期内）：压缩器行 —— 阈值/比率/Attack/Release/补偿 + 输入输出电平表 + 开关 */
    private JPanel buildCompressorRow() {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        row.setOpaque(false);
        mixCompToggle = new JToggleButton("压缩器 关");
        mixCompToggle.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mixCompToggle.setPreferredSize(new Dimension(76, 24));
        mixCompToggle.addActionListener(e -> {
            mixCompToggle.setText(mixCompToggle.isSelected() ? "压缩器 开" : "压缩器 关");
            scheduleLiveMix();
        });
        row.add(mixCompToggle);
        JLabel thL = new JLabel("阈值");
        thL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        thL.setForeground(C_SUB);
        row.add(thL);
        final JLabel thV = new JLabel("-20dB", SwingConstants.CENTER);
        thV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        thV.setForeground(C_SUB);
        mixCompThSlider = new JSlider(-60, 0, -20);
        mixCompThSlider.setPreferredSize(new Dimension(22, 58)); mixCompThSlider.setOrientation(JSlider.VERTICAL); mixCompThSlider.setUI(new RoundSliderUI(mixCompThSlider)); /* old: new Dimension(80, 20)) */;
        mixCompThSlider.setToolTipText("压缩阈值：超过该电平的部分被压缩");
        mixCompThSlider.addChangeListener(e -> {
            thV.setText(mixCompThSlider.getValue() + "dB");
            scheduleLiveMix();
        });
        row.add(mixCompThSlider);
        row.add(thV);
        JLabel rtL = new JLabel("比率");
        rtL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        rtL.setForeground(C_SUB);
        row.add(rtL);
        final JLabel rtV = new JLabel("4:1", SwingConstants.CENTER);
        rtV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        rtV.setForeground(C_SUB);
        mixCompRatioSlider = new JSlider(10, 80, 40);
        mixCompRatioSlider.setPreferredSize(new Dimension(22, 58)); mixCompRatioSlider.setOrientation(JSlider.VERTICAL); mixCompRatioSlider.setUI(new RoundSliderUI(mixCompRatioSlider)); /* old: new Dimension(80, 20)) */;
        mixCompRatioSlider.setToolTipText("压缩比率（1:1=不压缩，8:1=强力压缩）");
        mixCompRatioSlider.addChangeListener(e -> {
            rtV.setText((mixCompRatioSlider.getValue() / 10.0) + ":1");
            scheduleLiveMix();
        });
        row.add(mixCompRatioSlider);
        row.add(rtV);
        JLabel atL = new JLabel("启动");
        atL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        atL.setForeground(C_SUB);
        row.add(atL);
        final JLabel atV = new JLabel("10ms", SwingConstants.CENTER);
        atV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        atV.setForeground(C_SUB);
        mixCompAttSlider = new JSlider(1, 50, 10);
        mixCompAttSlider.setPreferredSize(new Dimension(22, 58)); mixCompAttSlider.setOrientation(JSlider.VERTICAL); mixCompAttSlider.setUI(new RoundSliderUI(mixCompAttSlider)); /* old: new Dimension(70, 20)) */;
        mixCompAttSlider.setToolTipText("Attack：压缩器启动速度（越小反应越快）");
        mixCompAttSlider.addChangeListener(e -> {
            atV.setText(mixCompAttSlider.getValue() + "ms");
            scheduleLiveMix();
        });
        row.add(mixCompAttSlider);
        row.add(atV);
        JLabel rlL = new JLabel("释放");
        rlL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        rlL.setForeground(C_SUB);
        row.add(rlL);
        final JLabel rlV = new JLabel("150ms", SwingConstants.CENTER);
        rlV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        rlV.setForeground(C_SUB);
        mixCompRelSlider = new JSlider(50, 500, 150);
        mixCompRelSlider.setPreferredSize(new Dimension(22, 58)); mixCompRelSlider.setOrientation(JSlider.VERTICAL); mixCompRelSlider.setUI(new RoundSliderUI(mixCompRelSlider)); /* old: new Dimension(70, 20)) */;
        mixCompRelSlider.setToolTipText("Release：压缩器恢复速度");
        mixCompRelSlider.addChangeListener(e -> {
            rlV.setText(mixCompRelSlider.getValue() + "ms");
            scheduleLiveMix();
        });
        row.add(mixCompRelSlider);
        row.add(rlV);
        JLabel mkL = new JLabel("补偿");
        mkL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mkL.setForeground(C_SUB);
        row.add(mkL);
        final JLabel mkV = new JLabel("0dB", SwingConstants.CENTER);
        mkV.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mkV.setForeground(C_SUB);
        mixCompMakeupSlider = new JSlider(-6, 12, 0);
        mixCompMakeupSlider.setPreferredSize(new Dimension(22, 58)); mixCompMakeupSlider.setOrientation(JSlider.VERTICAL); mixCompMakeupSlider.setUI(new RoundSliderUI(mixCompMakeupSlider)); /* old: new Dimension(70, 20)) */;
        mixCompMakeupSlider.setToolTipText("补偿增益：压缩后补回的响度");
        mixCompMakeupSlider.addChangeListener(e -> {
            mkV.setText((mixCompMakeupSlider.getValue() >= 0 ? "+" : "") + mixCompMakeupSlider.getValue() + "dB");
            scheduleLiveMix();
        });
        row.add(mixCompMakeupSlider);
        row.add(mkV);
        JLabel mtrL = new JLabel("电平");
        mtrL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        mtrL.setForeground(C_SUB);
        row.add(mtrL);
        mixCompInMeter = new JProgressBar(0, 1000);
        mixCompInMeter.setPreferredSize(new Dimension(60, 10));
        mixCompInMeter.setForeground(new Color(0x4fe3a0));
        mixCompInMeter.setToolTipText("输入电平");
        row.add(mixCompInMeter);
        mixCompOutMeter = new JProgressBar(0, 1000);
        mixCompOutMeter.setPreferredSize(new Dimension(60, 10));
        mixCompOutMeter.setForeground(new Color(0xe8b34b));
        mixCompOutMeter.setToolTipText("输出电平");
        row.add(mixCompOutMeter);
        return row;
    }

    /** 延迟时值 → 音符系数（相对 1/4 拍） */
    private static double delayNoteFactor(int idx) {
        switch (idx) {
            case 0:  return 1.0;    /* 1/4 */
            case 1:  return 0.5;    /* 1/8 */
            case 2:  return 0.25;   /* 1/16 */
            case 3:  return 0.125;  /* 1/32 */
            case 4:  return 0.75;   /* 附点 1/8 */
            default: return 0.375;  /* 附点 1/16 */
        }
    }

    /** M4：单声道兼容检查 —— 对最近一次混音输出做 L/R 相关性分析并弹窗报告 */
    private void checkMonoCompat() {
        if (currentIndex < 0 || currentIndex >= songs.size()) {
            statusLabel.setText("请先选择歌曲再做单声道检查");
            return;
        }
        final File out = mixResultFile(songs.get(currentIndex));
        if (out == null || !out.exists()) {
            statusLabel.setText("请先「应用混音并播放」生成混音，再做单声道检查");
            return;
        }
        statusLabel.setText("单声道兼容检查中…");
        new SwingWorker<double[], Void>() {
            @Override protected double[] doInBackground() {
                try { return StereoEngine.analyze(out); } catch (Exception e) { return null; }
            }
            @Override protected void done() {
                try {
                    double[] r = get();
                    if (r == null) { statusLabel.setText("单声道检查失败：无法读取混音文件"); return; }
                    double corr = r[0], loss = r[1];
                    String verdict;
                    if (corr >= 0.90) verdict = "优：下混单声道几乎无损失（损失 " + String.format("%.1f", loss) + " dB）";
                    else if (corr >= 0.70) verdict = "良好：下混损失较小（" + String.format("%.1f", loss) + " dB）";
                    else if (corr >= 0.50) verdict = "一般：下混损失 " + String.format("%.1f", loss) + " dB，建议适当收窄声场宽度";
                    else verdict = "风险：下混损失 " + String.format("%.1f", loss) + " dB，存在相位抵消风险，请降低「宽度」";
                    statusLabel.setText("单声道检查：" + verdict);
                    JOptionPane.showMessageDialog(mixDialog, verdict,
                            "单声道兼容检查（L/R 相关 " + String.format("%.2f", corr) + "）",
                            JOptionPane.INFORMATION_MESSAGE);
                } catch (Exception e) {
                    statusLabel.setText("单声道检查异常");
                }
            }
        }.execute();
    }

    /** 保存混音台窗口位置/尺寸（mix_window.json，下次打开恢复） */
    private void saveMixWindowState() {
        if (mixDialog == null || !mixDialog.isShowing()) return;
        try {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("x", mixDialog.getX());
            o.addProperty("y", mixDialog.getY());
            o.addProperty("w", mixDialog.getWidth());
            o.addProperty("h", mixDialog.getHeight());
            java.nio.file.Files.write(new java.io.File(MIX_WINDOW_FILE).toPath(),
                    o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    /** 恢复混音台窗口状态：越界/过小时 clamp 回屏幕可见范围，保证窗口永远能操作 */
    private void restoreMixWindowState() {
        try {
            java.io.File f = new java.io.File(MIX_WINDOW_FILE);
            if (!f.exists() || mixDialog == null) return;
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8)).getAsJsonObject();
            int x = o.get("x").getAsInt(), y = o.get("y").getAsInt();
            int w = Math.max(760, o.get("w").getAsInt());
            int h = Math.max(560, o.get("h").getAsInt());
            java.awt.Rectangle sb = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            w = Math.min(w, sb.width); h = Math.min(h, sb.height);
            x = Math.max(sb.x, Math.min(x, sb.x + sb.width - w));
            y = Math.max(sb.y, Math.min(y, sb.y + sb.height - h));
            mixDialog.setBounds(x, y, w, h);
        } catch (Exception ignored) {}
    }

    /** 刷新混音台 VU 电平表：读 C 内核 64 段频谱 → MASTER 双声道 + 每轨贡献电平 */
    private void refreshMixVu() {
        if (mixDialog == null || !mixDialog.isVisible()) return;
        if (!AudioEngine.AVAILABLE) return;
        float[] sp = AudioEngine.getSpectrum(64);
        if (sp == null || sp.length < 2) return;
        if (mixSpecPanel != null) mixSpecPanel.setData(sp);
        double peak = 0;
        for (float f : sp) peak = Math.max(peak, f);
        double lvl = Math.min(1.0, peak * 3.0);
        double ll = 0, rr = 0;
        for (int i = 0; i < sp.length / 2; i++) ll = Math.max(ll, sp[i]);
        for (int i = sp.length / 2; i < sp.length; i++) rr = Math.max(rr, sp[i]);
        ll = Math.min(1.0, ll * 3.0);
        rr = Math.min(1.0, rr * 3.0);
        boolean anySolo = false;
        for (int i = 0; i < MIX_N; i++) anySolo |= (mixSoloBtns[i] != null && mixSoloBtns[i].isSelected());
        double busA = 0, busB = 0;
        for (int i = 0; i < MIX_N; i++) {
            boolean muted = (mixMuteBtns[i] != null && mixMuteBtns[i].isSelected())
                    || (anySolo && (mixSoloBtns[i] == null || !mixSoloBtns[i].isSelected()));
            double contrib = muted ? 0 : lvl * mixSliders[i].getValue();   /* 3.0：VFader 值域 0-1，直接乘 */
            if (mixVus[i] != null) mixVus[i].setLevel(contrib);
            int busIdx = (mixBusCombos[i] != null) ? mixBusCombos[i].getSelectedIndex() : 0;
            if (busIdx == 1) busA += contrib;
            else if (busIdx == 2) busB += contrib;
        }
        if (mixBusAMeter != null) mixBusAMeter.setLevel(Math.min(1, busA));
        if (mixBusBMeter != null) mixBusBMeter.setLevel(Math.min(1, busB));
        if (mixMasterVuL != null) mixMasterVuL.setLevel(ll);
        if (mixMasterVuR != null) mixMasterVuR.setLevel(rr);
        /* 4.0 小4：过载告警——主输出 ≥ -0.5dBFS（≈0.944 线性）边缘检测，同一事件只记一次 */
        boolean clip = ll >= 0.944 || rr >= 0.944;
        if (clip) {
            if (!mixClipActive) {
                mixClipCount++;
                mixClipLast = System.currentTimeMillis();
                if (mixClipStatus != null) {
                    String t = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date(mixClipLast));
                    mixClipStatus.setText("过载告警：" + mixClipCount + " 次　最近 " + t + "（主输出 ≥ -0.5dBFS）");
                }
            }
            mixClipActive = true;
        } else {
            mixClipActive = false;
        }
        if (mixClipLight != null) {
            boolean blinkOn = System.currentTimeMillis() / 300 % 2 == 0;
            mixClipLight.setForeground(clip
                    ? (blinkOn ? new Color(0xF0, 0x5C, 0x5C) : new Color(0x8A, 0x33, 0x33))
                    : new Color(0x3F, 0xC2, 0x7C));
        }
    }

    /** 文件名安全化：去掉 Windows 非法字符，避免导出路径异常 */
    private static String safeFileName(String s) {
        if (s == null) return "未命名";
        return s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    /** 4.0 小1：推子数值 dB 双显（0-1 → 0-200% → -∞..+6dB） */
    private static String mixDbText(double v) {
        double p = v * 2.0;
        if (p <= 0.0001) return "-∞";
        return String.format("%+.1f", 20 * Math.log10(p));
    }

    /** 4.0 大3：读 WAV，应用增益与声像（pan -1..1，L 增益随 pan 左移增强），写新 WAV */
    private void applyMixToWav(File in, File out, double gain, double pan, boolean muted) throws Exception {
        javax.sound.sampled.AudioInputStream ais = javax.sound.sampled.AudioSystem.getAudioInputStream(in);
        javax.sound.sampled.AudioFormat fmt = ais.getFormat();
        int ch = fmt.getChannels();
        int bytesPer = fmt.getSampleSizeInBits() / 8;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] rbuf = new byte[65536];
        int rn;
        while ((rn = ais.read(rbuf)) > 0) bos.write(rbuf, 0, rn);
        byte[] data = bos.toByteArray();
        ais.close();
        if (muted) gain = 0;
        double lg = gain * (pan <= 0 ? 1 : 1 - pan * 0.5);
        double rg = gain * (pan >= 0 ? 1 : 1 + pan * 0.5);
        for (int i = 0; i + bytesPer * ch <= data.length; i += bytesPer * ch) {
            for (int c = 0; c < ch; c++) {
                double g = ch == 1 ? gain : (c == 0 ? lg : rg);
                int val = readSample(data, i + c * bytesPer, bytesPer);
                val = (int) Math.max(-32768, Math.min(32767, val * g));
                writeSample(data, i + c * bytesPer, bytesPer, val);
            }
        }
        javax.sound.sampled.AudioSystem.write(new javax.sound.sampled.AudioInputStream(
                new java.io.ByteArrayInputStream(data), fmt, data.length / fmt.getFrameSize()),
                javax.sound.sampled.AudioFileFormat.Type.WAVE, out);
    }

    private static int readSample(byte[] d, int off, int n) {
        int v = 0;
        for (int k = n - 1; k >= 0; k--) v = (v << 8) | (d[off + k] & 0xFF);
        if ((v & (1 << (n * 8 - 1))) != 0) v -= (1 << (n * 8));
        return v;
    }

    private static void writeSample(byte[] d, int off, int n, int v) {
        for (int k = 0; k < n; k++) { d[off + k] = (byte) (v & 0xFF); v >>= 8; }
    }

    /** 导出分轨：把人声/鼓/贝斯/旋律/吉他/钢琴 六轨单独导出 WAV（applyMix=true 时按当前混音参数处理） */
    private void exportStems(boolean applyMix) {
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        Song s = songs.get(currentIndex);
        File outDir = new File(MIX_DIR + "\\导出分轨");
        outDir.mkdirs();
        /* 4.0 小4：多核导出加速——先在 UI 线程把当前混音参数取好快照（Swing 组件非线程安全），
         * 再按可用核数并行处理 6 轨，串行等全部完成后弹窗。 */
        final double[] vols = new double[MIX_N];
        final double[] pans = new double[MIX_N];
        final boolean[] mutes = new boolean[MIX_N];
        final boolean[] exists = new boolean[MIX_N];
        int total = 0;
        for (int i = 0; i < MIX_N; i++) {
            exists[i] = (mixStemFiles[i] != null && mixStemFiles[i].exists());
            if (!exists[i]) continue;
            total++;
            vols[i] = mixSliders[i].getValue() * 2.0;
            pans[i] = (mixPans[i].getValue() - 0.5) * 2.0;
            mutes[i] = mixMuteBtns[i] != null && mixMuteBtns[i].isSelected();
        }
        if (total == 0) { statusLabel.setText("没有可导出的分轨（先跑 AI 分离）"); return; }
        final int nCores = Math.max(2, Math.min(total, Runtime.getRuntime().availableProcessors()));
        statusLabel.setText("多核并行导出分轨中（" + nCores + " 线程）…");
        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(nCores);
        final java.util.List<java.util.concurrent.Future<Integer>> futures = new java.util.ArrayList<>();
        final java.util.List<String> doneNames = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final boolean fm = applyMix;
        for (int i = 0; i < MIX_N; i++) {
            if (!exists[i]) continue;
            final int idx = i;
            final File out = new File(outDir, safeFileName(s.title) + "_" + MIX_STEMS[i] + (fm ? "_按混音" : "") + ".wav");
            futures.add(pool.submit(() -> {
                try {
                    if (fm) {
                        applyMixToWav(mixStemFiles[idx], out, vols[idx], pans[idx], mutes[idx]);
                    } else {
                        java.nio.file.Files.copy(mixStemFiles[idx].toPath(), out.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    doneNames.add(MIX_NAMES[idx]);
                    return 1;
                } catch (Exception ex) { return 0; }
            }));
        }
        pool.shutdown();
        new Thread(() -> {
            try {
                final int[] okRef = new int[]{0};
                for (java.util.concurrent.Future<Integer> f : futures) if (f.get() == 1) okRef[0]++;
                SwingUtilities.invokeLater(() -> {
                    StringBuilder sb = new StringBuilder();
                    for (String nm : doneNames) sb.append(nm).append(" ");
                    JOptionPane.showMessageDialog(mixDialog,
                            "已导出 " + okRef[0] + " 轨分轨（多核并行加速）" + (fm ? "（按当前混音参数）" : "") + "：\n" + outDir.getAbsolutePath() + "\n\n" + sb,
                            "导出分轨完成", JOptionPane.INFORMATION_MESSAGE);
                    try { java.awt.Desktop.getDesktop().open(outDir); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }).start();
    }

    /** 混音台进度条同步：定时刷新当前位置/总时长（拖动中跳过） */
    private void syncMixSeek() {
        if (mixSeek == null || mixDialog == null || !mixDialog.isVisible()) return;
        if (mixSeeking) return;
        if (!AudioEngine.AVAILABLE) return;
        long pos = AudioEngine.getPosition();
        long dur = AudioEngine.getDuration();
        if (dur > 0) {
            if (!mixSeek.getValueIsAdjusting()) mixSeek.setValue((int) (pos * 1000 / dur));
            if (mixTimeL != null) mixTimeL.setText(fmt(pos) + " / " + fmt(dur));
        }
    }

    /** 进入混音台：记住原播放模式并切到单曲循环（实时预览重混不被打断） */
    private void enterMixLoop() {
        if (mixPrevMode == null) mixPrevMode = playMode;
        playMode = PlayMode.REPEAT_ONE;
        if (modeBtn != null) modeBtn.setText(modeLabel());
        if (mixLoopToggle != null) mixLoopToggle.setSelected(true);
    }
    /** 退出混音台：恢复进入前的播放模式 */
    private void exitMixLoop() {
        if (mixPrevMode != null) {
            playMode = mixPrevMode;
            mixPrevMode = null;
            if (modeBtn != null) modeBtn.setText(modeLabel());
        }
    }
    private void closeMixDialog() {
        exitMixLoop();
        if (mixDialog != null) mixDialog.setVisible(false);
        if (mixFxDialog != null) mixFxDialog.setVisible(false);   /* 4.0.1：效果调音窗同步关闭 */
    }

    /** V2：一键预设/重置：音量、声像、混响、对拍、响度开关（6 轨） */
    private void applyPreset(int[] vols, int[] pans, int reverb, int delayMs, boolean loud) {
        for (int i = 0; i < MIX_N; i++) {
            if (mixSliders[i] != null) mixSliders[i].setValue(i < vols.length ? vols[i] / 200.0 : 0.5);   /* 3.0：int% → VFader 0-1 */
            if (mixPans[i] != null) mixPans[i].setValue(i < pans.length ? (pans[i] + 100) / 200.0 : 0.5);  /* 3.0：int声像 → Knob 0-1 */
            if (mixSoloBtns[i] != null) mixSoloBtns[i].setSelected(false);
            if (mixMuteBtns[i] != null) mixMuteBtns[i].setSelected(false);
        }
        if (mixReverbSlider != null) mixReverbSlider.setValue(reverb);
        if (mixDelaySlider != null) mixDelaySlider.setValue(delayMs);
        if (mixLoudToggle != null) { mixLoudToggle.setSelected(loud); mixLoudOn = loud; }
    }

    /* ---------- V2：自定义预设（USER_DIR\mixpresets.json） ---------- */
    private static final String MIX_PRESETS_JSON = USER_DIR + "\\mixpresets.json";
    private void loadMixPresets() {
        mixPresets.clear(); mixPresetNames.clear();
        try {
            File f = new File(MIX_PRESETS_JSON);
            if (!f.exists()) return;
            try (java.io.Reader r = new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8)) {
                com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                com.google.gson.JsonObject ps = root.getAsJsonObject("presets");
                if (ps == null) return;
                for (String k : ps.keySet()) { mixPresets.put(k, ps.get(k).getAsString()); mixPresetNames.add(k); }
            }
        } catch (Exception ignored) {}
    }
    private void saveMixPresets() {
        try {
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            com.google.gson.JsonObject ps = new com.google.gson.JsonObject();
            for (String k : mixPresets.keySet()) ps.addProperty(k, mixPresets.get(k));
            root.add("presets", ps);
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(MIX_PRESETS_JSON), StandardCharsets.UTF_8)) {
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root, w);
            }
        } catch (Exception ignored) {}
    }
    /** 保存当前设置：名字 → 数值串 */
    private void saveMixPreset() {
        String name = JOptionPane.showInputDialog(frame, "预设名字：", "保存自定义预设", JOptionPane.PLAIN_MESSAGE);
        if (name == null || name.trim().isEmpty()) return;
        name = name.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < MIX_N; i++) {
            /* 3.0：VFader/Knob 值域 0-1，存盘换算回 int（0-200% / -100..100 声像），与旧预设格式兼容 */
            sb.append((int) Math.round(mixSliders[i].getValue() * 200)).append(',')
              .append((int) Math.round((mixPans[i].getValue() - 0.5) * 200)).append(',');
        }
        sb.append(mixReverbSlider.getValue()).append(',');
        sb.append(mixDelaySlider.getValue()).append(',');
        sb.append(mixLoudOn ? 1 : 0);
        mixPresets.put(name, sb.toString());
        if (!mixPresetNames.contains(name)) mixPresetNames.add(name);
        saveMixPresets();
        refreshPresetButtons();
        statusLabel.setText("预设已保存：" + name);
    }
    /** 删除一个自定义预设（内置预设不在列表里，删不掉） */
    private void deleteMixPreset() {
        if (mixPresetNames.isEmpty()) { statusLabel.setText("暂无自定义预设可删除"); return; }
        Object sel = JOptionPane.showInputDialog(frame, "选择要删除的预设：", "删除自定义预设",
                JOptionPane.PLAIN_MESSAGE, null, mixPresetNames.toArray(new String[0]), mixPresetNames.get(0));
        if (sel == null) return;
        String name = sel.toString();
        int ok = JOptionPane.showConfirmDialog(frame, "确定删除预设「" + name + "」？", "删除预设", JOptionPane.YES_NO_OPTION);
        if (ok != JOptionPane.YES_OPTION) return;
        mixPresets.remove(name);
        mixPresetNames.remove(name);
        saveMixPresets();
        refreshPresetButtons();
        statusLabel.setText("已删除预设：" + name);
    }

    /** 刷新自定义预设按钮行 */
    private void refreshPresetButtons() {        if (mixPresetPanel == null) return;
        mixPresetPanel.removeAll();
        for (final String n : mixPresetNames) {
            JButton b = new JButton(n);
            b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            b.addActionListener(e -> {
                String v = mixPresets.get(n);
                if (v == null) return;
                String[] p = v.split(",");
                try {
                    /* 兼容旧 4 轨预设（11 段）与新版 6 轨预设（15 段） */
                    int ntracks = (p.length >= 15) ? MIX_N : 4;
                    int[] vols = new int[MIX_N], pans = new int[MIX_N];
                    for (int i = 0; i < MIX_N; i++) { vols[i] = 100; pans[i] = 0; }
                    for (int i = 0; i < ntracks; i++) { vols[i] = Integer.parseInt(p[i * 2]); pans[i] = Integer.parseInt(p[i * 2 + 1]); }
                    int base = (p.length >= 15) ? 12 : 8;
                    applyPreset(vols, pans, Integer.parseInt(p[base]), Integer.parseInt(p[base + 1]), p[base + 2].equals("1"));
                    statusLabel.setText("已载入预设：" + n);
                } catch (Exception ex) { statusLabel.setText("预设数据异常：" + n); }
            });
            mixPresetPanel.add(b);
        }
        mixPresetPanel.revalidate();
        mixPresetPanel.repaint();
        /* 对话框已显示后不再 pack：动态增删预设只 revalidate，避免把窗口撑大 */
        if (mixDialog != null && !mixDialog.isVisible()) mixDialog.pack();
    }

    /** 按当前滑杆/开关构建 ffmpeg 混音 filter_complex（V2：音量×响度增益 + 对拍延迟 + 声像 + 人声混响 + amix 保电平 + alimiter 防削波；6 轨：人声/鼓/贝斯/旋律/吉他/钢琴） */
    private String buildMixFilter() {
        StringBuilder fc = new StringBuilder();
        StringBuilder mainIn = new StringBuilder();
        StringBuilder mainLbl = new StringBuilder();   /* 4.0.1：最终 amix 输入标签必须紧贴 amix（前面不能有分号） */
        int mainCount = 0;
        StringBuilder busAIn = new StringBuilder();
        StringBuilder busALbl = new StringBuilder();
        int busACount = 0;
        StringBuilder busBIn = new StringBuilder();
        StringBuilder busBLbl = new StringBuilder();
        int busBCount = 0;
        boolean anySolo = false;
        for (int i = 0; i < MIX_N; i++) anySolo |= (mixSoloBtns[i] != null && mixSoloBtns[i].isSelected());
        int delayMs = (mixDelaySlider == null) ? 0 : mixDelaySlider.getValue();
        int reverb = (mixReverbSlider == null) ? 0 : mixReverbSlider.getValue();
        boolean loudOn = mixLoudOn;
        for (int i = 0; i < MIX_N; i++) {
            double vol = mixSliders[i].getValue() * 2.0;   /* 3.0：VFader 0-1 → 0-200%（乘 2，与旧 JSlider 一致） */
            /* 独奏/静音：solo 存在时只留 solo 轨；mute 轨直接静音 */
            boolean muted = (mixMuteBtns[i] != null && mixMuteBtns[i].isSelected())
                    || (anySolo && (mixSoloBtns[i] == null || !mixSoloBtns[i].isSelected()));
            /* 4.0 大2：总线分配（0=主 1=组A 2=组B）——标签带前缀防冲突（组A [a0].. 组B [b0].. 主 [n0]..） */
            int busIdx = (mixBusCombos[i] != null) ? mixBusCombos[i].getSelectedIndex() : 0;
            String lbl;
            StringBuilder target, targetLbl;
            if (busIdx == 1) { lbl = "a" + i; target = busAIn; targetLbl = busALbl; busACount++; }
            else if (busIdx == 2) { lbl = "b" + i; target = busBIn; targetLbl = busBLbl; busBCount++; }
            else { lbl = "n" + i; target = mainIn; targetLbl = mainLbl; mainCount++; }
            targetLbl.append('[').append(lbl).append(']');   /* 该轨最终进主 amix（或经总线后以 [gA]/[gB] 汇总） */
            if (muted) {
                target.append('[').append(i).append(":a]volume=0.0[").append(lbl).append("];");
                continue;
            }
            /* 响度先统一：目标 -14 LUFS 的线性增益（未测到则 1.0） */
            double gain = (loudOn && mixLoudGains[i] > 0) ? mixLoudGains[i] : 1.0;
            StringBuilder chain = new StringBuilder(String.format(java.util.Locale.US, "%.3f", vol * gain));
            /* 对拍微调：正=人声晚出（人声 adelay）；负=人声提前（其他三轨 adelay） */
            if (delayMs > 0 && i == 0) chain.append(",adelay=").append(delayMs).append(":all=1");
            if (delayMs < 0 && i != 0) chain.append(",adelay=").append(-delayMs).append(":all=1");
            /* 声像 Pan：p>0 右偏衰减左声道；p<0 左偏衰减右声道（3.0 旋钮 0-1 → -100..100） */
            int pan = (int) Math.round((mixPans[i].getValue() - 0.5) * 200);
            if (pan != 0) {
                double p = pan / 100.0;
                double lg = 1 - Math.max(0, p), rg = 1 + Math.min(0, p);
                chain.append(String.format(java.util.Locale.US, ",pan=stereo|c0=%.3f*c0|c1=%.3f*c1", lg, rg));
            }
            /* 人声混响（aecho 简易 KTV 混响）：强度 0-100 映射主/次衰减 */
            if (reverb > 0 && i == 0) {
                double d1 = 0.15 + 0.45 * reverb / 100.0;
                double d2 = d1 * 0.6;
                chain.append(String.format(java.util.Locale.US, ",aecho=0.8:0.7:45|90:%.3f|%.3f", d1, d2));
            }
            target.append('[').append(i).append(":a]volume=").append(chain).append('[').append(lbl).append("];");
        }
        double mv = (mixMasterSlider == null) ? 1.0 : mixMasterSlider.getValue() * 2.0;   /* 3.0：VFader 0-1 → 0-200% */
        /* 编组总线：组内 amix → 总线推子音量 → [gA]/[gB]（输入标签紧贴 amix；单轨直通防 amix 报错） */
        if (busACount > 0) {
            double bav = (mixBusAVol == null) ? 1.0 : mixBusAVol.getValue() * 2.0;
            if (busACount == 1) {
                fc.append(busAIn).append("volume=").append(String.format(java.util.Locale.US, "%.3f", bav)).append("[gA];");
            } else {
                fc.append(busAIn).append(busALbl)
                  .append("amix=inputs=").append(busACount)
                  .append(":normalize=0:duration=longest,volume=")
                  .append(String.format(java.util.Locale.US, "%.3f", bav)).append("[gA];");
            }
        }
        if (busBCount > 0) {
            double bbv = (mixBusBVol == null) ? 1.0 : mixBusBVol.getValue() * 2.0;
            if (busBCount == 1) {
                fc.append(busBIn).append("volume=").append(String.format(java.util.Locale.US, "%.3f", bbv)).append("[gB];");
            } else {
                fc.append(busBIn).append(busBLbl)
                  .append("amix=inputs=").append(busBCount)
                  .append(":normalize=0:duration=longest,volume=")
                  .append(String.format(java.util.Locale.US, "%.3f", bbv)).append("[gB];");
            }
        }
        fc.append(mainIn);
        if (busACount > 0) mainLbl.append("[gA]");
        if (busBCount > 0) mainLbl.append("[gB]");
        int total = mainCount + (busACount > 0 ? 1 : 0) + (busBCount > 0 ? 1 : 0);
        fc.append(mainLbl)
          .append("amix=inputs=").append(total)
          .append(":normalize=0:duration=longest,volume=")
          .append(String.format(java.util.Locale.US, "%.3f", mv))
          .append(",alimiter=limit=0.97[mx]");   /* MASTER 主音量（0-200%）→ 限幅防削波 */
        return fc.toString();
    }

    /** 按当前滑杆音量用 ffmpeg 混音（amix 保持电平 + alimiter 防削波），生成混音 wav 并播放 */
    /** V2：混音前响度先统一 —— 开关打开且各轨增益未测时，后台串行测 LUFS 并算增益（目标 -14，clamp ±12dB），完成后回调 */
    private void ensureMixLoudGains(final Runnable onDone) {
        if (!mixLoudOn) { onDone.run(); return; }
        boolean ready = true;
        for (int i = 0; i < MIX_N; i++) if (mixLoudGains[i] <= 0) { ready = false; break; }
        if (ready) { onDone.run(); return; }
        statusLabel.setText("响度先统一：测量各轨响度…");
        new Thread(() -> {
            for (int i = 0; i < MIX_N; i++) {
                if (mixStemFiles[i] == null || !mixStemFiles[i].exists()) continue;
                try {
                    Process p = new ProcessBuilder(PYTHON, LOUDNESS_SCRIPT, "--in", mixStemFiles[i].getAbsolutePath(), "--ffmpeg", FFMPEG)
                            .redirectErrorStream(true).start();
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                    p.waitFor();
                    Double lufs = parseLufs(sb.toString());
                    if (lufs != null) {
                        double db = -14.0 - lufs;
                        db = Math.max(-12.0, Math.min(12.0, db));
                        mixLoudGains[i] = Math.pow(10, db / 20.0);
                    }
                } catch (Exception ignored) {}
            }
            SwingUtilities.invokeLater(onDone);
        }).start();
    }

    /** 实时预览：任一滑杆/开关变化后 800ms 防抖，自动重新混音并续播 */
    private void scheduleLiveMix() {
        if (mixLiveToggle != null && !mixLiveToggle.isSelected()) return;
        if (mixLiveTimer != null) mixLiveTimer.restart();
    }
    /** 防抖到期：若没有混音在跑就触发一次 */
    private void doLiveMix() {
        if (mixRendering) return;
        statusLabel.setText("实时预览：重新混音中…");
        applyMix();
    }

    private void applyMix() {
        if (mixRendering) return;   /* 上一轮混音还没结束，跳过本次（下次变化再触发） */
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        final Song s = songs.get(currentIndex);
        for (File f : mixStemFiles) {
            if (f == null || !f.exists()) { statusLabel.setText("4 轨未就绪，请先分离"); return; }
        }
        mixRendering = true;
        final File out = mixResultFile(s);
        ensureMixLoudGains(() -> doApplyMix(s, out));
    }

    /** 混音主体（响度测量完成后执行）：ffmpeg 按 buildMixFilter() 混音并播放 */
    private void doApplyMix(final Song s, final File out) {
        statusLabel.setText("混音中…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    out.getParentFile().mkdirs();
                    String fcStr = buildMixFilter();
                    debugLog("[混音] filter=" + fcStr);
                    String[] cmd = {FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                            "-i", mixStemFiles[0].getAbsolutePath(),
                            "-i", mixStemFiles[1].getAbsolutePath(),
                            "-i", mixStemFiles[2].getAbsolutePath(),
                            "-i", mixStemFiles[3].getAbsolutePath(),
                            "-i", mixStemFiles[4].getAbsolutePath(),
                            "-i", mixStemFiles[5].getAbsolutePath(),
                            "-filter_complex", fcStr,
                            "-map", "[mx]", "-ac", "2", "-ar", "44100",
                            "-c:a", "pcm_s16le", out.getAbsolutePath()};
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                    StringBuilder mixErr = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) { if (mixErr.length() < 4000) mixErr.append(line).append('\n'); }
                    }
                    int rc = p.waitFor();
                    if (rc != 0) debugLog("[混音] ffmpeg 混音失败 rc=" + rc + " 输出=" + mixErr.toString().trim());
                    return rc;
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                mixRendering = false;   /* 释放混音锁，实时预览可继续触发 */
                try {
                    if (get() == 0 && out.exists()) {
                        playWithPost(out, s);
                    } else {
                        statusLabel.setText("混音失败，请重试");
                    }
                } catch (Exception e) {
                    statusLabel.setText("混音异常");
                }
            }
        }.execute();
    }

    /** 4.0 小2：换色后刷新通道条背景与彩边框 */
    private void refreshChanStyle(int i) {
        if (mixChanPanels[i] == null) return;
        Color cb = mixChanCols[mixChanColorIdx[i]];
        Color chanBg = Theme.dark
                ? new Color(cb.getRed() / 3, cb.getGreen() / 3, cb.getBlue() / 3)
                : new Color(cb.getRed() + (255 - cb.getRed()) * 82 / 100,
                        cb.getGreen() + (255 - cb.getGreen()) * 82 / 100,
                        cb.getBlue() + (255 - cb.getBlue()) * 82 / 100);
        mixChanPanels[i].setBackground(chanBg);
        mixChanPanels[i].setBorder(BorderFactory.createCompoundBorder(
                new RoundedLineBorder(cb, cb, 12, 2),
                new EmptyBorder(6, 6, 6, 6)));
    }

    /** 4.0 大1：效果器链 2.0 是否有节点启用 */
    private boolean fxChainEnabled() {
        return (mixFxDrive != null && mixFxDrive.getValue() > 0)
                || (mixFxFilter != null && mixFxFilter.getSelectedIndex() != 0)
                || (mixFxPhase != null && mixFxPhase.isSelected());
    }

    /* 混音产物后处理链（M2 智能降噪 + M1 压缩器 + M3 节奏延迟 + M4 立体声增强 + M5 母带链 + 4.0 效果器链2.0）：
     * 智能降噪 → 压缩器 → 节奏延迟 → 立体声增强 → 母带，后台处理避免卡 UI，
     * 任一环节失败自动降级播放原始混音。 */
    private void playWithPost(final File out, final Song s) {
        int width = (mixWidthSlider == null) ? 100 : mixWidthSlider.getValue();
        int pan = (mixPanSlider == null) ? 0 : mixPanSlider.getValue();
        final boolean stereo = (width != 100 || pan != 0);
        final boolean delayOn = (mixDelayMixSlider != null && mixDelayMixSlider.getValue() > 0);
        final boolean compOn = (mixCompToggle != null && mixCompToggle.isSelected());
        final boolean noiseOn = (mixNoiseToggle != null && mixNoiseToggle.isSelected());
        final boolean masterOn = (mixMasterToggle != null && mixMasterToggle.isSelected());
        final boolean fxOn = mixFxOn && fxChainEnabled();
        final boolean scOn = mixScOn && mixScTrigger != null && mixScTrigger.getSelectedIndex() > 0;
        if (!stereo && !delayOn && !compOn && !noiseOn && !masterOn && !fxOn && !scOn) { playMixedFile(out, s); return; }
        statusLabel.setText("效果处理中…");
        new SwingWorker<Integer, Void>() {
            CompressorEngine.Result compRes = null;
            MasteringEngine.MasterResult masterRes = null;
            @Override protected Integer doInBackground() {
                try {
                    File cur = out;
                    if (noiseOn) {
                        int mode = (mixNoiseMode == null) ? 0 : mixNoiseMode.getSelectedIndex();
                        double th = mixNoiseThSlider.getValue();
                        double dp = mixNoiseDepthSlider.getValue();
                        File f = new File(USER_DIR + "\\cache\\mix_noise_tmp.wav");
                        NoiseReduceEngine.process(cur, f, mode, th, dp);
                        cur = f;
                    }
                    if (compOn) {
                        double th = mixCompThSlider.getValue();
                        double rt = mixCompRatioSlider.getValue() / 10.0;
                        double att = mixCompAttSlider.getValue();
                        double rel = mixCompRelSlider.getValue();
                        double mk = mixCompMakeupSlider.getValue();
                        File c = new File(USER_DIR + "\\cache\\mix_comp_tmp.wav");
                        compRes = CompressorEngine.process(cur, c, th, rt, att, rel, mk);
                        cur = c;
                    }
                    if (delayOn) {
                        double bpm = 120.0;
                        Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
                        if (cs != null) { Double b = bpmCache.get(cs.path); if (b != null && b > 0) bpm = b; }
                        double ms = 60000.0 / bpm * delayNoteFactor(mixDelayNote == null ? 1 : mixDelayNote.getSelectedIndex());
                        double fb = mixDelayFbSlider.getValue() / 100.0;
                        double mx = mixDelayMixSlider.getValue() / 100.0;
                        File d = new File(USER_DIR + "\\cache\\mix_delay_tmp.wav");
                        DelayEngine.process(cur, d, ms, fb, mx);
                        cur = d;
                    }
                    if (stereo) {
                        File st = new File(USER_DIR + "\\cache\\mix_stereo_tmp.wav");
                        StereoEngine.process(cur, st, width, pan);
                        cur = st;
                    }
                    if (scOn) {
                        int trigIdx = mixScTrigger.getSelectedIndex() - 1;   /* 0=关 已排除 */
                        File trigF = (trigIdx >= 0 && trigIdx < MIX_N && mixStemFiles[trigIdx] != null)
                                ? mixStemFiles[trigIdx] : null;
                        if (trigF != null && trigF.exists()) {
                            File scOut = new File(USER_DIR + "\\cache\\mix_sc_tmp.wav");
                            SideChainEngine.process(cur, trigF, scOut, mixScThresh.getValue(),
                                    mixScAtt.getValue(), mixScRel.getValue(), mixScDepth.getValue() / 100.0);
                            cur = scOut;
                        }
                    }
                    if (masterOn) {
                        int tIdx = mixMasterTarget.getSelectedIndex();
                        int sIdx = mixMasterStrength.getSelectedIndex();
                        double tgt = tIdx == 0 ? -16.0 : tIdx == 1 ? -14.0 : tIdx == 2 ? -12.0 : -9.0;
                        double ratio = sIdx == 0 ? 2.0 : sIdx == 1 ? 4.0 : 8.0;
                        double thresh = sIdx == 0 ? -18.0 : sIdx == 1 ? -16.0 : -12.0;
                        File m = new File(USER_DIR + "\\cache\\mix_master_tmp.wav");
                        masterRes = MasteringEngine.master(cur, tgt, -1.5, ratio, thresh, 1.0, true);
                        MasteringEngine.writeWav16(m, masterRes.data, masterRes.sampleRate);
                        cur = m;
                    }
                    if (fxOn) {
                        File f = new File(USER_DIR + "\\cache\\mix_fxchain_tmp.wav");
                        EffectChainEngine.process(cur, f, mixFxDrive.getValue(), mixFxFilter.getSelectedIndex(),
                                mixFxCutoff.getValue(), mixFxPhase.isSelected());
                        cur = f;
                    }
                    return cur.exists() ? 1 : 0;
                } catch (Exception e) { return 0; }
            }
            @Override protected void done() {
                try {
                    if (compRes != null && mixCompInMeter != null) {
                        mixCompInMeter.setValue((int) Math.max(0, Math.min(1000, (compRes.inPeakDb + 60) / 60.0 * 1000)));
                        mixCompOutMeter.setValue((int) Math.max(0, Math.min(1000, (compRes.outPeakDb + 60) / 60.0 * 1000)));
                    }
                    if (masterRes != null && mixMasterLufsLabel != null) {
                        mixMasterLufsLabel.setText(String.format("LUFS %.1f → %.1f", masterRes.lufsIn, masterRes.lufsOut));
                    }
                    if (get() == 1) {
                        String name = fxOn ? "mix_fxchain_tmp.wav"
                                : (scOn ? "mix_sc_tmp.wav"
                                : (stereo ? "mix_stereo_tmp.wav"
                                : (delayOn ? "mix_delay_tmp.wav"
                                : (compOn ? "mix_comp_tmp.wav"
                                : (noiseOn ? "mix_noise_tmp.wav" : "mix_master_tmp.wav")))));
                        playMixedFile(new File(USER_DIR + "\\cache\\" + name), s);
                    } else {
                        playMixedFile(out, s);
                    }
                } catch (Exception ignored) { playMixedFile(out, s); }
            }
        }.execute();
    }

    /** 播放混音产物（续播原位），供 原混音 / 立体声增强后 共用；4.0.1：带全局变调（混音台与变调打通） */
    private void playMixedFile(File f, Song s) {
        statusLabel.setText("混音完成，播放自制混音版：" + s.display());
        long resume = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
        if (ktvTranspose != 0) {
            playMixedTransposed(f, s, ktvTranspose, resume);
            return;
        }
        if (AudioEngine.AVAILABLE) {
            if (AudioEngine.play(f.getAbsolutePath()) != 0) playFailed = true;
            else if (resume > 0) { try { AudioEngine.seek(resume); } catch (Throwable ignored) {} }
        }
    }

    /** 4.0.1：混音产物带全局变调播放（分轨混音 + 整曲变调统一）；失败自动回退原调混音 */
    private void playMixedTransposed(final File f, final Song s, final int semis, final long resume) {
        final int gen = playGen;   /* 4.0.1：捕获发起时世代，异步生成完成后凭它判断是否已被新切歌取代 */
        final File out = new File(USER_DIR + "\\cache\\mix_transposed_" + semis + ".wav");
        final double rate = Math.pow(2.0, semis / 12.0);
        final String ff = FFMPEG;
        if (!new File(ff).exists()) { statusLabel.setText("ffmpeg 不可用，无法变调"); return; }
        if (out.exists()) { playGeneratedMix(out, resume, "已变调混音：" + (semis > 0 ? "+" : "") + semis + " 半音", gen); return; }
        statusLabel.setText("混音变调中…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    int sr0 = probeSampleRate(ff, f.getAbsolutePath());
                    ProcessBuilder pb = new ProcessBuilder(ff, "-y", "-i", f.getAbsolutePath(),
                            "-af", String.format("asetrate=%d*%.6f,aresample=44100,atempo=%.6f", sr0, rate, 1.0 / rate),
                            "-ar", "44100", "-ac", "2", out.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    byte[] tmp = new byte[8192];
                    java.io.InputStream is = p.getInputStream();
                    int n;
                    while ((n = is.read(tmp)) > 0) { }
                    int rc = p.waitFor();
                    debugLog("[混音变调] ffmpeg rc=" + rc);
                    return rc;
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                try {
                    if (get() == 0 && out.exists()) {
                        playGeneratedMix(out, resume, "已变调混音：" + (semis > 0 ? "+" : "") + semis + " 半音", gen);
                    } else {
                        statusLabel.setText("混音变调失败，播放原调混音");
                        if (AudioEngine.AVAILABLE) {
                            if (AudioEngine.play(f.getAbsolutePath()) != 0) playFailed = true;
                            else if (resume > 0) { try { AudioEngine.seek(resume); } catch (Throwable ignored) {} }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }.execute();
    }

    /** 一键导出 Remix：按当前滑杆音量混音 → mp3/flac → 加入歌单（USER_DIR\remix） */
    private void exportRemix(final boolean toMp3) {
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        final Song s = songs.get(currentIndex);
        for (File f : mixStemFiles) {
            if (f == null || !f.exists()) { statusLabel.setText("4 轨未就绪，请先分离"); return; }
        }
        File dir = new File(USER_DIR + "\\remix");
        dir.mkdirs();
        String base = (s.title.isEmpty() ? new File(s.path).getName() : s.title).replaceAll("[\\\\/:*?\"<>|]", "_");
        File out = new File(dir, base + " (Remix)" + (toMp3 ? ".mp3" : ".flac"));
        int n = 2;
        while (out.exists()) {
            out = new File(dir, base + " (Remix " + n + ")" + (toMp3 ? ".mp3" : ".flac"));
            n++;
        }
        final File target = out;
        ensureMixLoudGains(() -> doExportRemix(s, target, toMp3));
    }

    /** 导出主体（响度测量完成后执行） */
    private void doExportRemix(final Song s, final File target, final boolean toMp3) {
        statusLabel.setText("正在导出 Remix（" + (toMp3 ? "MP3 320k" : "FLAC 无损") + "）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    String[] cmd = {FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                            "-i", mixStemFiles[0].getAbsolutePath(),
                            "-i", mixStemFiles[1].getAbsolutePath(),
                            "-i", mixStemFiles[2].getAbsolutePath(),
                            "-i", mixStemFiles[3].getAbsolutePath(),
                            "-i", mixStemFiles[4].getAbsolutePath(),
                            "-i", mixStemFiles[5].getAbsolutePath(),
                            "-filter_complex", buildMixFilter(),
                            "-map", "[mx]", "-ac", "2", "-ar", "44100",
                            "-c:a", (toMp3 ? "libmp3lame" : "flac"),
                            (toMp3 ? "-b:a" : "-compression_level"), (toMp3 ? "320k" : "8"),
                            target.getAbsolutePath()};
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                    drainQuiet(p);
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                try {
                    if (get() == 0 && target.exists()) {
                        Song ns = new Song();
                        ns.path = target.getAbsolutePath();
                        ns.title = target.getName().replaceAll("\\.(mp3|flac)$", "");
                        ns.artist = s.artist;
                        ns.format = toMp3 ? "mp3" : "flac";
                        ns.duration = s.duration;
                        songs.add(ns);
                        listModel.addElement(ns);
                        applyFilter();
                        appendToPlaylist(ns);
                        statusLabel.setText("已导出并加入歌单：" + ns.title);
                        JOptionPane.showMessageDialog(frame, "Remix 已导出并加入歌单：\n" + target.getAbsolutePath(),
                                "导出成功", JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        statusLabel.setText("导出失败，请重试");
                    }
                } catch (Exception e) {
                    statusLabel.setText("导出异常");
                }
            }
        }.execute();
    }

    /** 把新歌追加到 playlist.json（保持原 JSON 结构，下次启动仍在列表） */
    private void appendToPlaylist(Song ns) {
        try {
            java.io.File pf = new File(PLAYLIST);
            if (!pf.exists()) return;
            try (java.io.Reader r = new java.io.InputStreamReader(new java.io.FileInputStream(pf), StandardCharsets.UTF_8)) {
                com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                com.google.gson.JsonArray arr = root.getAsJsonArray("songs");
                if (arr == null) return;
                com.google.gson.JsonObject o = new com.google.gson.JsonObject();
                o.addProperty("path", ns.path);
                o.addProperty("title", ns.title);
                o.addProperty("artist", ns.artist);
                o.addProperty("duration", ns.duration);
                o.addProperty("format", ns.format);
                arr.add(o);
                try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(pf), StandardCharsets.UTF_8)) {
                    new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root, w);
                }
            }
        } catch (Exception ignored) {}
    }

    /* ==================== BPM 检测（numpy 自相关，切歌时后台跑，结果缓存） ==================== */
    private volatile boolean bpmDetecting = false;   /* 防并发：一次只跑一个检测进程 */
    private void detectBpmAsync(final Song s) {
        if (s == null || bpmCache.containsKey(s.path)) { refreshNpBpm(s); return; }
        if (bpmDetecting) return;   /* 正在检测别的歌就跳过，切回来再检 */
        bpmDetecting = true;
        new Thread(() -> {
            try {
                Process p = new ProcessBuilder(PYTHON, BPM_DETECTOR, "--in", s.path, "--ffmpeg", FFMPEG)
                        .redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                p.waitFor();
                double bpm = parseBpm(sb.toString());
                String key = parseKey(sb.toString());
                boolean changed = false;
                if (bpm > 0) { synchronized (bpmCache) { bpmCache.put(s.path, bpm); } changed = true; }
                if (key != null) { synchronized (keyCache) { keyCache.put(s.path, key); } changed = true; }
                if (changed) saveMetaCache();
                if (currentIndex >= 0 && currentIndex < songs.size() && songs.get(currentIndex).path.equals(s.path)) {
                    SwingUtilities.invokeLater(() -> refreshNpBpm(s));
                    SwingUtilities.invokeLater(() -> applySmartFx(s));   /* 4.0.1 beta：BPM 检测完成后补应用智能音效 */
                }
                if (changed) {
                    SwingUtilities.invokeLater(() -> { if (songTableModel != null) songTableModel.fireTableDataChanged(); });
                }
            } catch (Exception ignored) {
            } finally {
                bpmDetecting = false;
            }
        }).start();
    }
    private static double parseBpm(String out) {
        try {
            int i = out.indexOf("\"bpm\"");
            if (i < 0) return 0;
            int c = out.indexOf(':', i);
            int e = out.indexOf(',', c);
            if (e < 0) e = out.indexOf('}', c);
            if (e < 0) return 0;
            return Double.parseDouble(out.substring(c + 1, e).trim());
        } catch (Exception e) { return 0; }
    }
    private static String parseKey(String out) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"key\"\\s*:\\s*\"([^\"]*)\"").matcher(out);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) { return null; }
    }
    /* D6：BPM/调性缓存持久化（重启不丢，导入即入库） */
    private void saveMetaCache() {
        try {
            StringBuilder sb = new StringBuilder("{\"items\":[");
            java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
            synchronized (bpmCache) { keys.addAll(bpmCache.keySet()); }
            synchronized (keyCache) { keys.addAll(keyCache.keySet()); }
            synchronized (chordCache) { keys.addAll(chordCache.keySet()); }
            synchronized (melodyCache) { keys.addAll(melodyCache.keySet()); }
            boolean first = true;
            for (String path : keys) {
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"path\":\"").append(jsonStr(path)).append('"');
                Double b;
                synchronized (bpmCache) { b = bpmCache.get(path); }
                if (b != null && b > 0) sb.append(",\"bpm\":").append(b);
                String k;
                synchronized (keyCache) { k = keyCache.get(path); }
                if (k != null && !k.isEmpty()) sb.append(",\"key\":\"").append(jsonStr(k)).append('"');
                java.util.List<ComposerPanel.DetectedChord> cs;
                synchronized (chordCache) { cs = chordCache.get(path); }
                if (cs != null && !cs.isEmpty()) {
                    sb.append(",\"chords\":[");
                    for (int i = 0; i < cs.size(); i++) {
                        if (i > 0) sb.append(',');
                        ComposerPanel.DetectedChord c = cs.get(i);
                        sb.append("{\"start\":").append(c.start)
                          .append(",\"end\":").append(c.end)
                          .append(",\"beat\":").append(c.beat)
                          .append(",\"dur_beats\":").append(c.dur_beats)
                          .append(",\"root\":\"").append(jsonStr(c.root))
                          .append("\",\"quality\":\"").append(jsonStr(c.quality))
                          .append("\",\"name\":\"").append(jsonStr(c.name))
                          .append("\",\"confidence\":").append(c.confidence)
                          .append(",\"low_conf\":").append(c.low_conf).append('}');
                    }
                    sb.append(']');
                }
                MelodyMeta mm;
                synchronized (melodyCache) { mm = melodyCache.get(path); }
                if (mm != null && mm.midi != null && mm.notes > 0) {
                    sb.append(",\"melodyBpm\":").append(mm.bpm)
                      .append(",\"melodyMidi\":\"").append(jsonStr(mm.midi))
                      .append("\",\"melodyNotes\":").append(mm.notes);
                }
                sb.append('}');
            }
            sb.append("]}");
            java.nio.file.Files.write(new File(META_FILE).toPath(),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }
    private static String jsonStr(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }
    private void loadMetaCache() {
        try {
            File f = new File(META_FILE);
            if (!f.exists()) return;
            String t = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            MetaFile mf = new com.google.gson.Gson().fromJson(t, MetaFile.class);
            if (mf == null || mf.items == null) return;
            for (MetaItem it : mf.items) {
                if (it.path == null || it.path.isEmpty()) continue;
                if (it.bpm > 0) bpmCache.put(it.path, it.bpm);
                if (it.key != null && !it.key.isEmpty()) keyCache.put(it.path, it.key);
                if (it.chords != null && !it.chords.isEmpty()) chordCache.put(it.path, it.chords);
                if (it.melodyMidi != null && !it.melodyMidi.isEmpty() && it.melodyNotes > 0) {
                    File mm = new File(USER_DIR, it.melodyMidi);
                    if (mm.exists()) {
                        MelodyMeta m = new MelodyMeta();
                        m.bpm = it.melodyBpm;
                        m.midi = it.melodyMidi;
                        m.notes = it.melodyNotes;
                        melodyCache.put(it.path, m);
                    }
                }
            }
        } catch (Exception ignored) {}
    }
    static class MetaFile { java.util.List<MetaItem> items; }
    static class MetaItem { String path; double bpm; String key; java.util.List<ComposerPanel.DetectedChord> chords; double melodyBpm; String melodyMidi; int melodyNotes; }
    /** 人声旋律元信息（music_meta.json 持久化用；midi 存相对 USER_DIR 的路径，重启后按 USER_DIR 拼接） */
    static class MelodyMeta { double bpm; String midi; int notes; }
    /* 智能分组：BPM 区间匹配 */
    private boolean matchBpmFilter(Song s) {
        if (bpmFilterMode == 0) return true;
        Double b = bpmCache.get(s.path);
        if (b == null || b <= 0) return false;   /* 未分析的歌只在「全部」里出现 */
        if (bpmFilterMode == 1) return b < 90;
        if (bpmFilterMode == 2) return b >= 90 && b <= 120;
        return b > 120;
    }
    private void refreshNpBpm(Song s) {
        if (npBpm == null) return;
        if (s == null) { npBpm.setText("BPM --"); return; }
        Double b = bpmCache.get(s.path);
        if (b == null || b <= 0) npBpm.setText("BPM --");
        else npBpm.setText("BPM " + Math.round(b));
    }

    /* ==================== 四轨波形（混音台可视化，从 4 轨 wav 读包络） ==================== */
    /** 读 wav 的 data chunk，抽 2000 个 bucket 的 min/max 包络（双声道混合）。批量读，不在 UI 线程调用 */
    private static void loadWaveProfile(File f, float[][] out) {
        int BUCKETS = 2000;
        for (int i = 0; i < out.length; i++) java.util.Arrays.fill(out[i], 0f);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(12);
            while (raf.getFilePointer() + 8 <= raf.length()) {
                byte[] id = new byte[4];
                raf.readFully(id);
                int sz = Integer.reverseBytes(raf.readInt());
                if ("data".equals(new String(id, java.nio.charset.StandardCharsets.US_ASCII))) {
                    long dataStart = raf.getFilePointer();
                    long avail = Math.min(sz, raf.length() - dataStart);
                    int samples = (int) (avail / 2);
                    int per = Math.max(1, samples / BUCKETS);
                    byte[] buf = new byte[per * 2];
                    raf.seek(dataStart);
                    for (int b = 0; b < BUCKETS; b++) {
                        int got = raf.read(buf, 0, buf.length);
                        if (got < 2) break;
                        float mn = 1f, mx = -1f;
                        for (int i = 0; i + 1 < got; i += 2) {
                            short v = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                            float fv = v / 32768f;
                            if (fv < mn) mn = fv;
                            if (fv > mx) mx = fv;
                        }
                        if (mn > mx) { mn = 0f; mx = 0f; }
                        out[0][b] = mn;
                        out[1][b] = mx;
                    }
                    return;
                }
                raf.seek(raf.getFilePointer() + sz);
            }
        } catch (Exception ignored) {}
    }

    /** 波形面板：6 行包络图，高度随混音台滑杆音量缩放 */
    private class WavePanel extends JPanel {
        private final float[][][] profiles = new float[MIX_N][2][2000];
        private final Color[] COLORS = {
                new Color(0xFF, 0x6B, 0x81), new Color(0xFF, 0xD5, 0x4F),
                new Color(0x6B, 0xF2, 0x8E), new Color(0x4F, 0xC3, 0xF7),
                new Color(0xFF, 0x9F, 0x45), new Color(0xB0, 0x6C, 0xF0)};
        WavePanel() {
            setPreferredSize(new Dimension(420, MIX_N * 34 + 4));   /* 行高 34（保持适中），幅度用 25px 裁剪显示 */
            setBackground(new Color(0x16, 0x1B, 0x26));
        }
        void setProfile(int idx, float[][] prof) {
            for (int i = 0; i < 2; i++) System.arraycopy(prof[i], 0, profiles[idx][i], 0, 2000);
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int W = getWidth();
            int rowH = 28;   /* 4.0.1：波形每轨更紧凑，窗口更小 */
            int rowStep = rowH + 2;
            g2.setColor(getBackground());
            g2.fillRect(0, 0, W, getHeight());
            for (int tr = 0; tr < MIX_N; tr++) {
                int y = tr * rowStep + rowH / 2;
                /* 基线 */
                g2.setColor(new Color(0xFF, 0xFF, 0xFF, 22));
                g2.drawLine(0, y, W, y);
                /* 行内裁剪：幅度 25px 超出部分不污染相邻行 */
                g2.setClip(new java.awt.Rectangle(0, tr * rowStep, W, rowStep));
                double vol = (mixSliders[tr] != null) ? mixSliders[tr].getValue() : 1.0;   /* 3.02：VFader 0-1 直接映射波形幅度 */
                int amp = 22;   /* 4.0.1：幅度 22，行内紧凑显示 */
                g2.setColor(COLORS[tr]);
                /* 4.0.1：波形自适应宽度——2000 采样点始终铺满整个宽度，
                 * 窄窗口下按比例压缩（每像素合并多个采样），窗口多窄都显示全曲波形，不用拉宽窗口 */
                boolean wide = W > 2000;
                int step = wide ? W / 2000 : 1;
                for (int x = 0; x < W; x++) {
                    int b = wide ? (x / step) : (int) ((long) x * 2000 / W);
                    if (b >= 2000) break;
                    float mn = profiles[tr][0][b] * (float) vol;
                    float mx = profiles[tr][1][b] * (float) vol;
                    int y1 = y - (int) (mx * amp);
                    int y2 = y - (int) (mn * amp);
                    if (y2 < y1) { int t = y1; y1 = y2; y2 = t; }
                    if (y2 - y1 < 1) y2 = y1 + 1;
                    g2.drawLine(x, y1, x, y2);
                }
                g2.setClip(null);
            }
            g2.dispose();
        }
    }

    /* ==================== 音频指纹（歌词声纹对齐）：同一首歌不同版本也能认出来 ==================== */
    /** 启动时加载指纹缓存 fingerprints.json */
    private void loadFingerprints() {
        try {
            File f = new File(FINGERPRINTS);
            if (!f.exists()) return;
            try (java.io.Reader r = new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8)) {
                com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                com.google.gson.JsonObject songs = root.getAsJsonObject("songs");
                if (songs == null) return;
                for (String path : songs.keySet()) {
                    com.google.gson.JsonObject o = songs.getAsJsonObject(path);
                    com.google.gson.JsonArray arr = o.getAsJsonArray("vec");
                    if (arr == null || arr.size() == 0) continue;
                    double[] vec = new double[arr.size()];
                    for (int i = 0; i < arr.size(); i++) vec[i] = arr.get(i).getAsDouble();
                    fpCache.put(path, vec);
                    if (o.has("duration")) fpDurCache.put(path, o.get("duration").getAsDouble());
                }
            }
        } catch (Exception ignored) {}
    }
    private void saveFingerprints() {
        try {
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            com.google.gson.JsonObject songs = new com.google.gson.JsonObject();
            synchronized (fpCache) {
                for (java.util.Map.Entry<String, double[]> e : fpCache.entrySet()) {
                    com.google.gson.JsonObject o = new com.google.gson.JsonObject();
                    com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
                    for (double v : e.getValue()) arr.add(v);
                    o.add("vec", arr);
                    Double d = fpDurCache.get(e.getKey());
                    if (d != null) o.addProperty("duration", d);
                    songs.add(e.getKey(), o);
                }
            }
            root.add("songs", songs);
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(FINGERPRINTS), StandardCharsets.UTF_8)) {
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root, w);
            }
        } catch (Exception ignored) {}
    }
    /** 后台算当前歌指纹（没有缓存才算）；matchAfter 非空表示算完自动声纹匹配歌词 */
    private void detectFingerprintAsync(final Song s, final Song matchAfter) {
        if (s == null) return;
        if (fpCache.containsKey(s.path)) {
            if (matchAfter != null) matchByFingerprint(matchAfter);
            return;
        }
        if (fpWorking) { fpPendingMatch = matchAfter; return; }  /* 已有任务在跑：记下待匹配，跑完补 */
        fpWorking = true;
        new Thread(() -> {
            try {
                Process p = new ProcessBuilder(PYTHON, FINGERPRINTER, "--in", s.path, "--ffmpeg", FFMPEG)
                        .redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                p.waitFor();
                double[] vec = parseFpVec(sb.toString());
                double dur = parseFpDur(sb.toString());
                if (vec != null && vec.length > 0) {
                    synchronized (fpCache) {
                        fpCache.put(s.path, vec);
                        if (dur > 0) fpDurCache.put(s.path, dur);
                    }
                    saveFingerprints();
                }
            } catch (Exception ignored) {
            } finally {
                fpWorking = false;
                final Song pending = fpPendingMatch;
                fpPendingMatch = null;
                if (pending != null) SwingUtilities.invokeLater(() -> matchByFingerprint(pending));
            }
        }).start();
    }
    private static double[] parseFpVec(String out) {
        try {
            int i = out.indexOf("\"vec\"");
            if (i < 0) return null;
            int c = out.indexOf('[', i);
            int e = out.indexOf(']', c);
            if (c < 0 || e < 0) return null;
            String[] parts = out.substring(c + 1, e).split(",");
            double[] vec = new double[parts.length];
            for (int k = 0; k < parts.length; k++) vec[k] = Double.parseDouble(parts[k].trim());
            return vec;
        } catch (Exception e) { return null; }
    }
    private static double parseFpDur(String out) {
        try {
            int i = out.indexOf("\"duration\"");
            if (i < 0) return 0;
            int c = out.indexOf(':', i);
            int e = out.indexOf(',', c);
            if (e < 0) e = out.indexOf('}', c);
            if (e < 0) return 0;
            return Double.parseDouble(out.substring(c + 1, e).trim());
        } catch (Exception e) { return 0; }
    }
    /** 声纹匹配：用当前歌指纹找库内最相似（时长接近）的歌，命中则应用它的歌词 */
    private void matchByFingerprint(final Song target) {
        if (target == null) return;
        final double[] tvec = fpCache.get(target.path);
        if (tvec == null || tvec.length == 0) {
            detectFingerprintAsync(target, target);
            statusLabel.setText("正在提取当前歌的音频指纹…");
            return;
        }
        new Thread(() -> {
            double best = -1;
            Song bestSong = null;
            synchronized (fpCache) {
                for (java.util.Map.Entry<String, double[]> e : fpCache.entrySet()) {
                    if (e.getKey().equals(target.path)) continue;
                    Double d2 = fpDurCache.get(e.getKey());
                    if (d2 != null && target.duration > 0 && (d2 < target.duration * 0.65 || d2 > target.duration * 1.35)) continue;
                    double s = cosine(tvec, e.getValue());
                    if (s > best) { best = s; bestSong = findByPath(e.getKey()); }
                }
            }
            final Song hit = bestSong;
            final double score = best;
            SwingUtilities.invokeLater(() -> {
                if (hit != null && score > 0.93) {
                    File lrc = lrcFileFor(hit.path);
                    if (lrc != null && lrc.exists()) {
                        applyLyricsFrom(lrc, hit);
                        statusLabel.setText("声纹匹配成功：" + target.displayShort() + " → 使用《" + hit.displayShort() + "》的歌词（相似度 " + String.format("%.0f", score * 100) + "%）");
                    } else {
                        statusLabel.setText("声纹匹配到《" + hit.displayShort() + "》，但它没有本地歌词");
                    }
                } else {
                    statusLabel.setText("声纹匹配：库内没有相似歌曲的歌词（相似度不足），可手动搜索歌词");
                }
            });
        }).start();
    }
    private static double cosine(double[] a, double[] b) {
        int n = Math.min(a.length, b.length);
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < n; i++) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
        return dot / (Math.sqrt(na) * Math.sqrt(nb) + 1e-12);
    }
    private Song findByPath(String path) {
        for (Song s : songs) if (s.path.equals(path)) return s;
        return null;
    }
    /** 用指定歌的歌词文件刷新当前歌词显示（声纹匹配后调用） */
    private void applyLyricsFrom(File lrc, Song source) {
        lrcModel.clear();
        setLrcTitle("歌词 · " + source.display());
        List<LrcLine> lines = parseLrc(lrc);
        for (LrcLine l : lines) lrcModel.addElement(l);
        transLines.clear();
        File tr = new File(lrc.getAbsolutePath().replaceAll("\\.lrc$", ".tr.lrc"));
        if (tr.exists()) {
            List<LrcLine> tl = parseLrc(tr);
            for (LrcLine l : tl) transLines.add(l.text);
            while (transLines.size() < lrcModel.size()) transLines.add("");
        }
        if (npLrcModel != null) {
            npLrcModel.clear();
            for (int i = 0; i < lrcModel.size(); i++) npLrcModel.addElement(lrcModel.get(i));
        }
        if (lyricOverlay != null && lyricOverlay.isOn()) lyricOverlay.setLines(lines);
        syncLyrics(0);   /* 从 0 重新同步当前行 */
    }

    /* ==================== 响度统一（EBU R128）：歌曲响度拉齐，切歌音量不忽大忽小 ==================== */
    private void loadLoudness() {
        try {
            File f = new File(LOUDNESS_JSON);
            if (!f.exists()) return;
            try (java.io.Reader r = new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8)) {
                com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                com.google.gson.JsonObject songs = root.getAsJsonObject("songs");
                if (songs == null) return;
                for (String path : songs.keySet()) {
                    loudCache.put(path, songs.get(path).getAsDouble());
                }
            }
        } catch (Exception ignored) {}
    }
    private void saveLoudness() {
        try {
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            com.google.gson.JsonObject songs = new com.google.gson.JsonObject();
            synchronized (loudCache) {
                for (java.util.Map.Entry<String, Double> e : loudCache.entrySet()) {
                    songs.addProperty(e.getKey(), e.getValue());
                }
            }
            root.add("songs", songs);
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(LOUDNESS_JSON), StandardCharsets.UTF_8)) {
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root, w);
            }
        } catch (Exception ignored) {}
    }
    /** 后台测当前歌响度（惰性，测完自动应用增益） */
    private void detectLoudnessAsync(final Song s) {
        if (s == null || loudCache.containsKey(s.path)) return;
        if (loudWorking) return;
        loudWorking = true;
        new Thread(() -> {
            try {
                Process p = new ProcessBuilder(PYTHON, LOUDNESS_SCRIPT, "--in", s.path, "--ffmpeg", FFMPEG)
                        .redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                p.waitFor();
                Double lufs = parseLufs(sb.toString());
                if (lufs != null) {
                    synchronized (loudCache) { loudCache.put(s.path, lufs); }
                    saveLoudness();
                    if (currentIndex >= 0 && currentIndex < songs.size() && songs.get(currentIndex).path.equals(s.path)) {
                        SwingUtilities.invokeLater(() -> applyVolume());
                    }
                }
            } catch (Exception ignored) {
            } finally {
                loudWorking = false;
            }
        }).start();
    }
    private static Double parseLufs(String out) {
        try {
            int i = out.indexOf("\"lufs\"");
            if (i < 0) return null;
            int c = out.indexOf(':', i);
            int e = out.indexOf(',', c);
            if (e < 0) e = out.indexOf('}', c);
            if (e < 0) return null;
            return Double.parseDouble(out.substring(c + 1, e).trim());
        } catch (Exception e) { return null; }
    }
    /** 当前歌的响度增益：目标 -14 LUFS，clamp ±6dB */
    private double loudnessGain() {
        if (!loudnessOn) return 1.0;
        if (currentIndex < 0 || currentIndex >= songs.size()) return 1.0;
        Double lufs = loudCache.get(songs.get(currentIndex).path);
        if (lufs == null) return 1.0;
        double db = -14.0 - lufs;
        db = Math.max(-6.0, Math.min(6.0, db));
        return Math.pow(10, db / 20.0);
    }
    /** 应用音量（滑块值 × 响度增益，clamp 0-100），所有音量入口统一走这里 */
    private void applyVolume() {
        if (!AudioEngine.AVAILABLE) return;
        double g = loudnessGain();
        int v = (int) Math.round(volumeSlider.getValue() * g * fadeFactor);
        AudioEngine.setVolume(Math.max(0, Math.min(100, v)));
        /* 动态音质均衡：音量变了 → 重算补偿曲线并重发 EQ（Bose Active EQ 同款思路） */
        recalcDynEq();
        refreshQualityEq();
        pushEQToEngine();
    }
    private void toggleLoudness() {
        loudnessOn = !loudnessOn;
        if (loudBtn != null) {
            loudBtn.setText(loudnessOn ? "响度 自动" : "响度 关");
            loudBtn.setForeground(loudnessOn ? C_ACCENT : C_SUB);
        }
        applyVolume();
        statusLabel.setText(loudnessOn ? "响度统一已开启：歌曲音量自动拉齐" : "响度统一已关闭");
        saveState();
    }

    /* ==================== 4.3：淡入淡出 / 自动串烧（DJ 接歌） ==================== */
    private volatile boolean fadeOn = true;        /* 淡入淡出开关（默认开） */
    private volatile boolean djMixOn = false;      /* 自动串烧开关：按 BPM 找最近的下一首 */
    private volatile double fadeFactor = 1.0;      /* 0..1 当前淡入淡出系数（tick 每 500ms 更新） */
    private static final long FADE_IN_MS = 1500;   /* 开头淡入 1.5 秒 */
    private static final long FADE_OUT_MS = 3000;  /* 结尾淡出 3 秒 */
    private volatile long lastFadeSetVol = -1;

    private void toggleFade() {
        fadeOn = !fadeOn;
        if (!fadeOn) { fadeFactor = 1.0; applyVolume(); }
        refreshFadeBtns();
        statusLabel.setText(fadeOn ? "淡入淡出已开启：切歌淡入 1.5s、播完前 3s 淡出" : "淡入淡出已关闭");
        saveState();
    }

    private void toggleDjMix() {
        djMixOn = !djMixOn;
        refreshFadeBtns();
        statusLabel.setText(djMixOn ? "自动串烧已开启：每首放完自动挑 BPM 最接近的下一首接歌" : "自动串烧已关闭");
        saveState();
    }

    private void refreshFadeBtns() {
        if (fadeBtn != null) {
            fadeBtn.setText(fadeOn ? "淡入淡出 开" : "淡入淡出 关");
            fadeBtn.setForeground(fadeOn ? C_ACCENT : C_SUB);
            fadeBtn.repaint();
        }
        if (djBtn != null) {
            djBtn.setText(djMixOn ? "串烧 开" : "串烧 关");
            djBtn.setForeground(djMixOn ? C_ACCENT : C_SUB);
            djBtn.repaint();
        }
    }

    /** tick 每 500ms 调用：按当前位置/时长算淡入淡出系数，只在变化时改引擎音量（不改用户音量滑块） */
    private void updateFade(long pos, long dur) {
        double f = 1.0;
        if (fadeOn && dur > FADE_IN_MS + FADE_OUT_MS + 500) {
            if (pos < FADE_IN_MS) f = Math.max(0.0, Math.min(1.0, (double) pos / FADE_IN_MS));
            long rem = dur - pos;
            if (rem < FADE_OUT_MS) f = Math.min(f, Math.max(0.0, (double) rem / FADE_OUT_MS));
        }
        fadeFactor = f;
        if (!AudioEngine.AVAILABLE) return;
        int v = (int) Math.round(volumeSlider.getValue() * loudnessGain() * f);
        v = Math.max(0, Math.min(100, v));
        if (v != lastFadeSetVol) {
            lastFadeSetVol = v;
            AudioEngine.setVolume(v);
        }
    }

    /** 自动串烧：在当前列表里（从下一首往后找最多 30 首）挑 BPM 最接近的一首（兼容半速/倍速），都不合适就顺延 */
    private int pickDjNext() {
        int n = songs.size();
        if (n <= 1) return (currentIndex + 1) % n;
        Double cb = bpmCache.get(songs.get(currentIndex).path);
        if (cb == null || cb <= 0) return (currentIndex + 1) % n;
        int best = -1;
        double bestDiff = Double.MAX_VALUE;
        int limit = Math.min(n - 1, 30);
        for (int step = 1; step <= limit; step++) {
            int i = (currentIndex + step) % n;
            Double b = bpmCache.get(songs.get(i).path);
            if (b == null || b <= 0) continue;
            double diff = Math.abs(b - cb);
            diff = Math.min(diff, Math.min(Math.abs(b * 2 - cb), Math.abs(b / 2 - cb)));
            if (diff < bestDiff) { bestDiff = diff; best = i; }
            if (bestDiff <= 3.0) break;
        }
        if (best >= 0 && bestDiff <= Math.max(12.0, cb * 0.12)) {
            opLog("串烧接歌：" + songs.get(currentIndex).displayShort() + " → " + songs.get(best).displayShort()
                    + String.format("（BPM %.0f → %.0f）", cb, bpmCache.get(songs.get(best).path)));
            return best;
        }
        return (currentIndex + 1) % n;
    }

    private void applyPreset(int preset) {        if (preset < 0 || preset >= EQ_PRESETS.length) return;
        int[] g = EQ_PRESETS[preset];
        for (int i = 0; i < 10; i++) {
            if (mixEqSliders != null && mixEqSliders[i] != null) mixEqSliders[i].setValue(g[i]);   /* 混音台 EQ 推子联动 */
            if (eqSliders[i] != null) eqSliders[i].setValue(g[i]);   /* 触发监听自动应用到引擎 */
            else if (AudioEngine.AVAILABLE) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, g[i] + qualityEQ[i] + vocalChainEQ[i])));
        }
        if (AudioEngine.AVAILABLE) {
            int fx = (preset < EQ_PRESET_EFFECTS.length) ? EQ_PRESET_EFFECTS[preset] : 0;
            AudioEngine.setEffect(fx);
        }
        currentPreset = preset;
        currentFxCode = (preset < EQ_PRESET_EFFECTS.length) ? EQ_PRESET_EFFECTS[preset] : 0;   /* 4.0.3：预设联动效果模式高亮 */
        if (eqModeBtn != null) eqModeBtn.setText(EQ_PRESET_NAMES[preset]);   /* 按钮显示当前模式 */
        /* AI 调音/一键应用时同步音效台按钮高亮（原来只有手点才会刷新，切歌自动应用后界面停在旧状态） */
        if (eqPresetBtns != null) {
            for (int k = 0; k < eqPresetBtns.size(); k++) eqPresetBtns.get(k).setOn(k == currentPreset);
        }
        if (eqFxBtns != null) {
            int[] codes = {0, 2, 4, 5, 6, 7, 8, 9, 10, 11};
            for (int k = 0; k < eqFxBtns.size() && k < codes.length; k++) eqFxBtns.get(k).setOn(codes[k] == currentFxCode);
        }
        statusLabel.setText("均衡器预设已应用：" + EQ_PRESET_NAMES[preset] + "（" +
                (EQ_PRESET_NAMES[preset].equals("平直") ? "全部归零" : "10 段 EQ 已调整") + "）");
    }

    /** AI 自动调音（4.0.4）：频谱特征优先（缺什么补什么），无频谱时按 BPM 兜底并后台补算，
     *  频谱算出后若仍是这首歌则自动优化预设 —— 对标 QQ音乐"大模型音效"的每首歌独特调音。 */
    private void applySmartFx(Song s) {
        if (!smartFxOn || spaceMode != 0 || s == null || s.path.equals(smartFxAppliedFor)) return;
        float[] spec = aiSpecCache.get(s.path);
        if (spec != null) {
            smartFxAppliedFor = s.path;
            int preset = aiPresetFromSpectrum(spec);
            String why = aiSpectrumDesc(spec);
            if (preset == 3) {
                /* 频谱三段均衡 → 用 BPM 细分（慢歌人声/快歌律动），频谱+BPM 双因子 */
                Double b = bpmCache.get(s.path);
                if (b != null && b > 0) {
                    if (b < 85) preset = 12;
                    else if (b < 120) preset = 3;
                    else if (b < 150) preset = 9;
                    else preset = 10;
                    why = String.format("%.0f BPM", b) + " · " + why;
                }
            }
            applyPreset(preset);
            statusLabel.setText("AI 调音：" + EQ_PRESET_NAMES[preset] + "（" + why + "）");
            return;
        }
        /* 频谱还没算好：立即给个基线（有 BPM 按 BPM，没有先按流行），保证切歌瞬间推子/按钮就有反应，
           同时后台分析频谱，算好后自动细化 */
        smartFxAppliedFor = s.path;
        Double b = bpmCache.get(s.path);
        int preset;
        String why;
        if (b != null && b > 0) {
            if (b < 85) preset = 12;          /* 慢歌：人声清晰 */
            else if (b < 120) preset = 3;     /* 中速：流行 */
            else if (b < 150) preset = 9;     /* 快歌：杜比（重低音+环绕） */
            else preset = 10;                 /* 超快：DJ（超重低音+高频打点） */
            why = String.format("%.0f BPM，频谱分析中…", b);
        } else {
            preset = 3;                       /* BPM 也没测出来：先上流行基线，别让界面没反应 */
            why = "频谱分析中…（暂按流行）";
        }
        applyPreset(preset);
        statusLabel.setText("AI 调音：" + EQ_PRESET_NAMES[preset] + "（" + why + "）");
        analyzeSpectrumAsync(s);
    }

    /** 后台频谱分析：ffmpeg 截前 25 秒转立体声 wav → FFT 平均频谱 → 缓存 → 回头优化预设（不卡界面，时长压短提速） */
    private void analyzeSpectrumAsync(Song s) {
        if (s == null || !aiSpecBusy.add(s.path)) return;
        final String path = s.path;
        new Thread(() -> {
            java.io.File tmp = null;
            try {
                tmp = java.io.File.createTempFile("ai_spec_", ".wav");
                ProcessBuilder pb = new ProcessBuilder(FFMPEG, "-y", "-i", path,
                        "-t", "25", "-ac", "2", "-ar", "44100", "-f", "wav", tmp.getAbsolutePath());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                if (!p.waitFor(25, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); }
                int[] srOut = new int[1];
                float[][] data = MasteringEngine.readWav(tmp, srOut);
                if (data[0].length < 4096) return;
                float[] spec = MasteringEngine.averageSpectrum(data, srOut[0]);
                aiSpecCache.put(path, spec);
                /* 顺带算母带建议（响度/峰值/声场宽度，立体声采样）：一键母带和母带窗口可直接套用 */
                try {
                    double lufs = MasteringEngine.measureLUFS(data, srOut[0]);
                    double peak = MasteringEngine.peakDb(data);
                    double w = MasteringEngine.measureWidth(data);
                    aiMasterAdvice.put(path, masterAdvice(lufs, peak, w));
                } catch (Throwable ignored) {}
                javax.swing.SwingUtilities.invokeLater(() -> {
                    Song cur = currentSongOrNull();
                    if (cur != null && cur.path.equals(path) && smartFxOn) {
                        smartFxAppliedFor = "";        /* 允许频谱结果覆盖 BPM 基线 */
                        applySmartFx(cur);
                    }
                });
            } catch (Exception ignored) {
            } finally {
                if (tmp != null) tmp.delete();
                aiSpecBusy.remove(path);
            }
        }, "ai-spec").start();
    }

    /** 频谱 → 预设：以中频为基准看频谱斜率（音乐天然"低频强、高频弱"，用绝对电平会全军覆没）：
     *  高频相对中频低于 -22dB 说明闷 → 提亮；高于 -12dB 说明偏亮 → 平直防过亮；低频相对中频过强 → 提亮平衡 */
    private int aiPresetFromSpectrum(float[] spec) {
        double[] dev = bandDeviation(spec);   /* dev = {low, mid, high} 相对整体均值的 dB 偏差 */
        double highToMid = dev[2] - dev[1];
        double lowToMid = dev[0] - dev[1];
        if (highToMid < -22.0) return 2;      /* 高频明显闷 → 高音增强 */
        if (highToMid > -12.0) return 6;      /* 高频偏亮 → 平直（不再加亮，避免刺耳） */
        if (lowToMid < -8.0) return 1;        /* 低频明显弱 → 低音增强 */
        if (lowToMid > 10.0) return 2;        /* 低频过重 → 提亮平衡 */
        if (dev[1] < -8.0) return 12;         /* 中频偏薄（人声闷）→ 人声清晰 */
        return 3;                             /* 三段相对均衡 → 流行 */
    }

    /** 计算低(50-250Hz)/中(250-4kHz)/高(4-20kHz) 三段的段平均电平（跳过 <-70dB 的空段，
     *  避免 20-40Hz、18-20kHz 这类天然空段把均值拖垮），并返回相对整体均值的 dB 偏差 */
    private double[] bandDeviation(float[] spec) {
        double[][] ranges = {{50, 250}, {250, 4000}, {4000, 20000}};
        int n = spec.length;
        double[] db = new double[3];
        int[] cnt = new int[3];
        for (int b = 0; b < n; b++) {
            double f = 20.0 * Math.pow(1000.0, (double) b / (n - 1));   /* 20Hz~20kHz 对数映射 */
            if (spec[b] < -70f) continue;                               /* 空段（无内容）不参与统计 */
            for (int i = 0; i < 3; i++) {
                if (f >= ranges[i][0] && f < ranges[i][1]) { db[i] += spec[b]; cnt[i]++; }
            }
        }
        for (int i = 0; i < 3; i++) if (cnt[i] > 0) db[i] /= cnt[i];   /* 段平均 dBFS */
        double avg = (db[0] + db[1] + db[2]) / 3.0;
        return new double[]{db[0] - avg, db[1] - avg, db[2] - avg};
    }

    /** 母带建议参数（与一键母带同一套规则）：响度/峰值/声场宽度 → {targetLufs, peakCeil, ratio, thresh, width} */
    private double[] masterAdvice(double lufs, double peak, double width) {
        double targetLufs = -14, peakCeil = -1.0, ratio = 4.0, thresh = -16.0, w = 1.0;
        if (lufs > -8) { ratio = 2.0; thresh = -18.0; targetLufs = -12; }
        else if (lufs < -18) { ratio = 8.0; thresh = -12.0; targetLufs = -14; }
        if (peak > -0.5) peakCeil = -0.8;
        else if (peak < -3) peakCeil = -1.5;
        if (width > 0.02 && width < 0.2) w = Math.max(1.05, Math.min(1.5, 0.24 / width));
        return new double[]{targetLufs, peakCeil, ratio, thresh, w};
    }

    /** 频谱特征中文描述（给状态栏用）：高频/低频相对中频的斜率 */
    private String aiSpectrumDesc(float[] spec) {
        double[] dev = bandDeviation(spec);
        return String.format("高频%+.0fdB · 低频%+.0fdB（相对中频）", dev[2] - dev[1], dev[0] - dev[1]);
    }

    /** 4.0.1 beta-B：智能音效开关 */
    private void toggleSmartFx() {
        smartFxOn = !smartFxOn;
        smartFxAppliedFor = "";   /* 重开时对新歌重新应用 */
        if (smartFxBtn != null) smartFxBtn.setText(smartFxOn ? "AI 调音 开" : "AI 调音 关");
        saveState();
        statusLabel.setText(smartFxOn ? "AI 调音已开启：切歌自动分析频谱匹配音效" : "AI 调音已关闭");
    }

    /** 4.0.1 beta-③：空间音频档位菜单（虚拟声场/环境混响/3D环绕 = 环绕/混响/杜比 预设+效果） */
    private void showSpaceMenu(JComponent inv) {
        JPopupMenu m = new JPopupMenu();
        for (int i = 0; i < SPACE_NAMES.length; i++) {
            final int idx = i;
            JMenuItem it = new JMenuItem((spaceMode == i ? "✓ " : "") + SPACE_NAMES[i]);
            it.addActionListener(e -> {
                spaceMode = idx;
                applySpaceMode();
                saveState();
            });
            m.add(it);
        }
        m.show(inv, 0, inv.getHeight());
    }

    /** 4.0.1 beta-③：应用空间音频档位（直接复用 EQ 预设：环绕/混响/杜比各有特征曲线+引擎效果） */
    private void applySpaceMode() {
        if (!AudioEngine.AVAILABLE) return;
        switch (spaceMode) {
            case 1: applyPreset(8); break;    /* 虚拟声场 = 环绕预设（效果 环绕） */
            case 2: applyPreset(11); break;   /* 环境混响 = 混响预设（效果 混响） */
            case 3: applyPreset(9); break;    /* 3D环绕   = 杜比预设（效果 杜比） */
            default: AudioEngine.setEffect(0); applyPreset(6); break;  /* 关闭：效果关 + EQ 平直 */
        }
        if (spaceBtn != null) spaceBtn.setText(spaceMode == 0 ? "空间音频" : "空间 " + SPACE_NAMES[spaceMode]);
        statusLabel.setText("空间音频：" + SPACE_NAMES[spaceMode] + (spaceMode == 0 ? "" : " 已应用"));
    }

    /* ================= HiFi 比特直通（4.2 大功能1） ================= */
    /* 开启：备份当前音效 → 退出分离模式 → 旁路 EQ/空间/混响/响度/智能音效/平衡染色，按原生规格播放；
       关闭：把备份的音效原样恢复。仅旁路上层 DSP 开关，不碰 C 内核输出通路、不做独占输出。 */
    private void setHifiDirect(boolean on) {
        Song cur = currentSongOrNull();
        if (on) {
            /* 1) 备份当前音效状态，供关闭后恢复 */
            hifiBackup.clear();
            hifiBackup.put("preset", currentPreset);
            hifiBackup.put("space", spaceMode);
            hifiBackup.put("smart", smartFxOn);
            hifiBackup.put("loud", loudnessOn);
            hifiBackup.put("rev", revOn);
            hifiBackup.put("boost", vocalBoostPct);
            hifiBackup.put("balance", balanceSlider.getValue());
            hifiBackup.put("qualityEQ", qualityEQ.clone());
            hifiBackup.put("vc", vcOn);
            hifiBackup.put("vcDe", vcDeEsser);
            hifiBackup.put("vcEx", vcExciter);
            hifiBackup.put("vcMo", vcMouth);

            /* 2) 退出所有分离模式，回到原始音频源 */
            vocalMode = false; instMode = false; karaMode = false;
            npKaraOn = false; ktvMode = false;
            vocalWavPath = null; instWavPath = null; karaWavPath = null;
            updateModeButtonColor();
            if (vocalBtn != null) vocalBtn.setText("AI人声");
            if (instBtn != null) instBtn.setText("不插电");
            if (karaBtn != null) karaBtn.setText("纯伴奏");

            /* 3) 旁路全部染色 DSP */
            smartFxOn = false; smartFxAppliedFor = "";
            spaceMode = 0;
            revOn = false; applyReverbParams();
            loudnessOn = false;
            if (loudBtn != null) { loudBtn.setText("响度 关"); loudBtn.setForeground(C_SUB); }
            applyVolume();
            java.util.Arrays.fill(qualityEQ, 0);   /* 旁路音质补偿层，避免叠加染色 */
            vcOn = false;                          /* 旁路人声打磨链，偏移清零 */
            java.util.Arrays.fill(vocalChainEQ, 0);
            applyPreset(6);                       /* EQ 平直 + 引擎效果置 0 */
            balanceSlider.setValue(0);
            if (AudioEngine.AVAILABLE) AudioEngine.setBalance(0);
            vocalBoostPct = 50;
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1 && cur != null) resumeOriginalTrack(cur);
            if (AudioEngine.AVAILABLE) AudioEngine.setEffect(0);
            hifiOn = true;
            if (AudioEngine.AVAILABLE) AudioEngine.setBitPerfect(1);
            if (AudioEngine.AVAILABLE) AudioEngine.setSuperRes(0);   /* 直通与臻境超解析互斥 */
            statusLabel.setText("HiFi 直通已开启：原生规格播放，EQ/空间/混响/响度/智能音效/实时母带已旁路");
        } else {
            /* 1) 恢复备份的音效状态 */
            smartFxOn = Boolean.TRUE.equals(hifiBackup.get("smart"));
            smartFxAppliedFor = "";
            loudnessOn = Boolean.TRUE.equals(hifiBackup.get("loud"));
            revOn = Boolean.TRUE.equals(hifiBackup.get("rev"));
            applyReverbParams();
            spaceMode = (Integer) hifiBackup.getOrDefault("space", 0);
            applySpaceMode();
            int[] qeq = (int[]) hifiBackup.get("qualityEQ");
            if (qeq != null) System.arraycopy(qeq, 0, qualityEQ, 0, 10);
            vcOn = Boolean.TRUE.equals(hifiBackup.get("vc"));
            vcDeEsser = (Integer) hifiBackup.getOrDefault("vcDe", 0);
            vcExciter = (Integer) hifiBackup.getOrDefault("vcEx", 0);
            vcMouth = (Integer) hifiBackup.getOrDefault("vcMo", 0);
            computeVocalChainEQ();
            int preset = (Integer) hifiBackup.getOrDefault("preset", 6);
            applyPreset(preset);
            if (vcEntryBtn != null) { vcEntryBtn.setText(vcOn ? "打磨 开" : "打磨 关"); vcEntryBtn.setOn(vcOn); }
            int bal = (Integer) hifiBackup.getOrDefault("balance", 0);
            balanceSlider.setValue(bal);
            if (AudioEngine.AVAILABLE) AudioEngine.setBalance(bal);
            int boost = (Integer) hifiBackup.getOrDefault("boost", 50);
            vocalBoostPct = boost;
            if (loudBtn != null) { loudBtn.setText(loudnessOn ? "响度 自动" : "响度 关"); loudBtn.setForeground(loudnessOn ? C_ACCENT : C_SUB); }
            applyVolume();
            if (boost != 50) { try { applyVocalBoost(boost); } catch (Exception ignored) {} }
            hifiOn = false;
            if (AudioEngine.AVAILABLE) AudioEngine.setBitPerfect(0);
            if (AudioEngine.AVAILABLE) AudioEngine.setSuperRes(qualityIndex == 4 ? 1 : 0);   /* 恢复臻境档的超解析状态 */
            if (AudioEngine.AVAILABLE && rtMasterLevel > 0) AudioEngine.setRealtimeMaster(rtMasterLevel);   /* 直通期间被旁路，退出后重新接上母带 */
            statusLabel.setText("已退出 HiFi 直通，恢复原音效设置");
        }
        refreshHifiButton();
        updateHifiSpecLabel();
        saveState();
    }

    /** 刷新 HiFi 直通按钮文本与高亮 */
    private void refreshHifiButton() {
        if (hifiBtn == null) return;
        hifiBtn.setText(hifiOn ? "直通 开" : "直通 关");
        hifiBtn.setOn(hifiOn);
    }

    /* ==================== 4.2 实时母带总线 ==================== */
    /** 档位显示名：实时母带 关/轻/中/强/中国风 */
    private String rtMasterName() {
        String[] n = {"关", "轻", "中", "强", "中国风"};
        return "实时母带 " + n[Math.max(0, Math.min(4, rtMasterLevel))];
    }

    /** 下发档位到 C 引擎（多段压缩 + 声场加宽 + 软限幅），刷新按钮；notify=true 时写状态栏并持久化 */
    private void applyRealtimeMaster(boolean notify) {
        /* 母带必须走 DSP 链路：HiFi 直通会整段绕过 EQ/音效/母带，所以切到非关档时自动退出直通 */
        if (rtMasterLevel > 0 && hifiOn) {
            setHifiDirect(false);
        }
        if (AudioEngine.AVAILABLE) {
            try { AudioEngine.setRealtimeMaster(rtMasterLevel); } catch (Throwable ignored) {}
        }
        if (rtMasterBtn != null) {
            rtMasterBtn.setText(rtMasterName());
            rtMasterBtn.setOn(rtMasterLevel > 0);
        }
        if (notify && statusLabel != null) {
            String[] desc = {"已关闭实时母带", "轻档：低频更实，声场略宽",
                    "中档：三段压缩成型，低频扎实、人声更立、声场更宽", "强档：明显冲击力与宽声场（最抓耳，也最挑歌）",
                    "中国风档：不压缩、不加宽，泛音激励让古筝更脆、笛子更透，大鼓只加一点厚度"};
            statusLabel.setText("实时母带：" + desc[Math.max(0, Math.min(4, rtMasterLevel))]);
            saveState();
        }
    }

    /** 后台探测当前曲目输出规格并回填标签（SwingWorker 不卡 UI） */
    private void updateHifiSpecLabel() {
        if (hifiSpecLab == null) return;
        Song s = currentSongOrNull();
        if (s == null) { hifiSpecLab.setText("未选曲目"); return; }
        hifiSpecLab.setText("读取规格…");
        final Song fs = s;
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() { return probeTrackSpec(fs); }
            @Override protected void done() {
                String spec;
                try { spec = get(); } catch (Exception e) { spec = "规格读取失败"; }
                String extra = "";
                try {
                    if (AudioEngine.AVAILABLE && AudioEngine.getState() > 0) {
                        int ob = AudioEngine.getOutputBits();
                        if (ob > 0) extra = " · 输出 " + ob + "bit";
                    }
                } catch (Throwable ignored) {}
                if (hifiOn) extra += " · 原生直通";
                hifiSpecLab.setText(spec + extra);
            }
        }.execute();
    }

    /** 探测曲目格式/采样率/位深/声道/码率，返回可读规格串；ffprobe 缺失时降级到扩展名与 MP3 帧头码率。 */
    private String probeTrackSpec(Song s) {
        if (s == null || s.path.isEmpty()) return "—";
        String ff = ffmpegPath();
        String codec = "", sr = "", ch = "", bits = "", bitrate = "";
        try {
            if (ff != null) {
                String fp = ff.replace("ffmpeg.exe", "ffprobe.exe");
                if (new File(fp).exists()) {
                    Process pp = new ProcessBuilder(fp, "-v", "error", "-select_streams", "a:0",
                            "-show_entries", "stream=codec_name,sample_rate,channels,bits_per_sample:format=bit_rate",
                            "-of", "default=noprint_wrappers=1", s.path).redirectErrorStream(true).start();
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(pp.getInputStream()));
                    String l;
                    while ((l = br.readLine()) != null) {
                        String[] kv = l.split("=", 2);
                        if (kv.length != 2) continue;
                        String v = kv[1].trim();
                        if ("codec_name".equals(kv[0])) codec = v;
                        else if ("sample_rate".equals(kv[0])) sr = v;
                        else if ("channels".equals(kv[0])) ch = v;
                        else if ("bits_per_sample".equals(kv[0])) bits = v;
                        else if ("bit_rate".equals(kv[0])) bitrate = v;
                    }
                    pp.waitFor();
                } else {
                    /* 无 ffprobe：解析 ffmpeg -i 的 Audio: 行（codec / 采样率 / 声道 / 采样格式→位深 / 码率） */
                    Process p = new ProcessBuilder(ff, "-i", s.path).redirectErrorStream(true).start();
                    java.io.BufferedReader br2 = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                    String l;
                    java.util.regex.Matcher m;
                    while ((l = br2.readLine()) != null) {
                        if (!l.contains("Audio:")) continue;
                        m = java.util.regex.Pattern.compile("Audio:\\s*([\\w\\-]+)").matcher(l);
                        if (m.find() && codec.isEmpty()) codec = m.group(1);
                        m = java.util.regex.Pattern.compile("(\\d{4,5})\\s*Hz").matcher(l);
                        if (m.find() && sr.isEmpty()) sr = m.group(1);
                        m = java.util.regex.Pattern.compile("(mono|stereo|\\d+\\s*channels)").matcher(l);
                        if (m.find() && ch.isEmpty()) {
                            String c = m.group(1).toLowerCase();
                            ch = c.startsWith("mono") ? "1" : c.startsWith("stereo") ? "2" : c.replaceAll("\\D", "");
                        }
                        /* 位深：优先括号内真实位深 "(24 bit)"；否则 pcm 整数采样格式映射；fltp/s32 浮点位深无参考意义，留空 */
                        if (bits.isEmpty()) {
                            m = java.util.regex.Pattern.compile("(\\d+)\\s*bit").matcher(l);
                            if (m.find()) bits = m.group(1);
                            else {
                                m = java.util.regex.Pattern.compile("(s16p?|s24p?|pcm_s16|pcm_s24)").matcher(l);
                                if (m.find()) bits = m.group(1).startsWith("s16") || m.group(1).contains("s16") ? "16" : "24";
                            }
                        }
                        m = java.util.regex.Pattern.compile("(\\d+)\\s*kb/s").matcher(l);
                        if (m.find() && bitrate.isEmpty()) bitrate = m.group(1) + "000";
                    }
                    p.waitFor();
                }
            }
        } catch (Exception ignored) {}
        /* 码率兜底：MP3 读帧头 */
        if (bitrate.isEmpty() || "N/A".equalsIgnoreCase(bitrate)) {
            int k = mp3BitrateKbps(s.path);
            if (k > 0) bitrate = String.valueOf(k) + "000";
        }
        StringBuilder sb = new StringBuilder();
        String fmt = (s.format == null || s.format.isEmpty())
                ? (codec.isEmpty() ? "音频" : codec.toUpperCase()) : s.format.toUpperCase();
        sb.append(fmt);
        if (!sr.isEmpty()) {
            try {
                int v = Integer.parseInt(sr);
                sb.append(" · ").append(v >= 1000 ? (v / 1000.0) + "kHz" : v + "Hz");
            } catch (Exception ignored) { sb.append(" · ").append(sr); }
        }
        boolean lossy = codec.matches("(?i)mp3|aac|opus|vorbis|wma|m4a|ogg|atrac|mp3float");
        if (!bits.isEmpty() && !"0".equals(bits) && !lossy) sb.append(" · ").append(bits).append("bit");
        if (!ch.isEmpty()) {
            String cn = "1".equals(ch) ? "单声道" : "2".equals(ch) ? "立体声" : ch + "声道";
            sb.append(" · ").append(cn);
        }
        if (!bitrate.isEmpty()) {
            try {
                long b = Long.parseLong(bitrate);
                if (b > 0) sb.append(" · ").append(String.format("%.0f", b / 1000.0)).append("kbps");
            } catch (Exception ignored) {}
        }
        return sb.toString();
    }

    /** 快速探测单曲码率（返回 "320k"/"1411k"/"—"）：ffprobe 优先，其次解析 ffmpeg -i，最后 MP3 帧头兜底
     *  只取 bit_rate，单个文件几十毫秒；主界面「码率」列靠它自动爬取 */
    /** 真实平均码率（kbps）= 文件字节 × 8 / 时长。ffmpeg 的 header 码率对 VBR / 带封面文件会偏，
     *  所以以「体积÷时长」为准；MP3 再和首帧 CBR 值交叉校验（CBR 用标称值，VBR 用真实平均）。 */
    private String probeBitrate(Song s) {
        if (s == null || s.path == null || s.path.isEmpty()) return "—";
        File f = new File(s.path);
        if (!f.exists() || f.length() <= 0) return "—";
        double dur = s.duration;
        if (dur <= 1.0) dur = probeDurationSec(s.path);   /* 扫描结果缺失时才调 ffmpeg */
        if (dur <= 1.0) {                                  /* 时长也拿不到：退回 ffmpeg header 码率 */
            String ff = ffmpegPath();
            if (ff != null) {
                try {
                    Process p = new ProcessBuilder(ff, "-i", s.path).redirectErrorStream(true).start();
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                    String l;
                    while ((l = br.readLine()) != null) {
                        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*kb/s").matcher(l);
                        if (m.find()) { p.destroy(); return fmtKbps(Double.parseDouble(m.group(1))); }
                    }
                    p.waitFor();
                } catch (Exception ignored) {}
            }
            return "—";
        }
        long len = f.length();
        String lower = s.path.toLowerCase();
        long overhead = 0;
        if (lower.endsWith(".mp3")) {
            overhead = id3v2Size(f);            /* ID3v2 标签（封面常几十 KB）不进音频码率 */
            if (id3v1Present(f)) overhead += 128;
        }
        double avgKbps = Math.max(0, len - overhead) * 8.0 / dur / 1000.0;
        if (lower.endsWith(".mp3")) {
            int first = mp3BitrateKbps(s.path);   /* 首帧码率：CBR 文件等于标称码率 */
            if (first > 0 && avgKbps > 0 && Math.abs(first - avgKbps) <= Math.max(8.0, avgKbps * 0.08)) {
                return fmtKbps(first);
            }
        }
        return fmtKbps(avgKbps);
    }

    /** ID3v2 标签总字节数（含头），无标签返回 0 */
    private static long id3v2Size(File f) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            if (raf.length() < 10) return 0;
            raf.seek(0);
            byte[] h = new byte[10];
            raf.readFully(h);
            if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') return 0;
            long size = ((h[6] & 0x7F) << 21) | ((h[7] & 0x7F) << 14) | ((h[8] & 0x7F) << 7) | (h[9] & 0x7F);
            return 10 + size + ((h[5] & 0x10) != 0 ? 10 : 0);   /* 有 footer 再加 10 */
        } catch (Exception e) { return 0; }
    }

    /** MP3 末尾是否有 ID3v1（128 字节） */
    private static boolean id3v1Present(File f) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            if (raf.length() < 128) return false;
            raf.seek(raf.length() - 128);
            byte[] b = new byte[3];
            raf.readFully(b);
            return b[0] == 'T' && b[1] == 'A' && b[2] == 'G';
        } catch (Exception e) { return false; }
    }

    /** 用 ffmpeg 解析时长（秒）；失败返回 0 */
    private double probeDurationSec(String path) {
        String ff = ffmpegPath();
        if (ff == null) return 0;
        try {
            Process p = new ProcessBuilder(ff, "-i", path).redirectErrorStream(true).start();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String l;
            double sec = 0;
            while ((l = br.readLine()) != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("Duration: (\\d+):(\\d+):(\\d+\\.?\\d*)").matcher(l);
                if (m.find()) {
                    sec = Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Double.parseDouble(m.group(3));
                    break;
                }
            }
            p.waitFor();
            return sec;
        } catch (Exception e) { return 0; }
    }

    /** 统一显示：320k / 846k / 1623k（整数 kbps，和播放器里看到的口径一致） */
    private static String fmtKbps(double kbps) {
        if (kbps <= 0) return "—";
        long k = Math.round(kbps);
        if (k >= 1000) return k + "k";   /* 1623k，避免 1.6fk 这种看不出精度的写法 */
        return k + "k";
    }

    /** 后台把当前歌单所有曲目的码率补齐（单线程顺序爬，避免 ffmpeg 并发抢 CPU），每 20 首刷新一次表格 */
    private void probeAllBitratesAsync() {
        if (bitrateProbing) return;
        bitrateProbing = true;
        final java.util.List<Song> snap = new java.util.ArrayList<>(songs);
        Thread t = new Thread(() -> {
            int done = 0;
            try {
                for (Song s : snap) {
                    if (s == null || s.path == null) continue;
                    if (bitrateCache.containsKey(s.path)) continue;
                    bitrateCache.put(s.path, probeBitrate(s));
                    if (++done % 20 == 0) javax.swing.SwingUtilities.invokeLater(() -> songTableModel.fireTableDataChanged());
                }
            } finally {
                bitrateProbing = false;
                javax.swing.SwingUtilities.invokeLater(() -> songTableModel.fireTableDataChanged());
            }
        }, "bitrate-probe");
        t.setDaemon(true);
        t.start();
    }

    /** 4.0.1：主界面 EQ/音效台变化 → 混音台 EQ 推子跟随（双向联动防重入；混音台推子 → 主界面已有反向） */
    private void syncMixEqFromMain() {        if (mixEqSyncing || mixEqSliders == null) return;
        mixEqSyncing = true;
        try {
            for (int i = 0; i < 10; i++) {
                if (mixEqSliders[i] != null && eqSliders[i] != null) {
                    int v = eqSliders[i].getValue();
                    mixEqSliders[i].setValue(v);
                    if (mixEqValLabels[i] != null) mixEqValLabels[i].setText((v > 0 ? "+" : "") + v + "dB");
                }
            }
        } finally {
            mixEqSyncing = false;
        }
    }

    /* ---- 音质选择：标准 / HQ / SQ / HiFi（循环切，每档配一套 EQ） ---- */
    /** 左键：手动切换档位（当前歌临时生效；自动跟随模式下点一下即退出跟随） */
    private void cycleQuality() {
        if (hifiOn) { statusLabel.setText("HiFi 直通中：先退出直通再切换音质档位"); return; }
        if (qualityAuto) qualityAuto = false;   /* 手动干预一次 → 退出自动跟随 */
        qualityIndex = (qualityIndex + 1) % QUALITY_NAMES.length;
        applyQuality(qualityIndex, true);
    }

    /** 右键：开关「切歌自动匹配音质」 */
    private void toggleQualityAuto() {
        qualityAuto = !qualityAuto;
        if (qualityAuto) {
            if (currentIndex >= 0 && currentIndex < songs.size()) {
                autoApplyQualityFor(songs.get(currentIndex));
            }
        }
        if (qualityBtn != null) qualityBtn.setText(qualityAuto ? "音质 自动" : "音质 " + QUALITY_NAMES[qualityIndex]);
        statusLabel.setText(qualityAuto ? "音质自动跟随已开启：切歌自动匹配该歌音质"
                : "音质自动跟随已关闭：手动档位保持不变（右键可重新开启）");
    }

    /** 歌曲音质档位 → 音质 index（HiFi→3 / SQ→2 / HQ→1 / 标准→0） */
    private static int qualityToIndex(String q) {
        if ("HiFi".equals(q)) return 3;
        if ("SQ".equals(q)) return 2;
        if ("HQ".equals(q)) return 1;
        return 0;
    }

    /** 切歌自动匹配：自动跟随开启时，把音质档位切到当前歌曲识别出的音质（未识别则即时识别） */
    private void autoApplyQualityFor(Song s) {
        if (hifiOn) return;   /* HiFi 直通中：不自动叠加音质补偿层，保持原生 */
        if (!qualityAuto || s == null) return;
        String q = s.quality;
        if (q == null) q = detectQuality(s);
        int idx = qualityToIndex(q);
        if (idx != qualityIndex) applyQuality(idx, false);
    }

    /* 把 10 段 EQ 应用到引擎：手动 EQ（滑块值）+ 音质补偿曲线叠加，clamp ±12。
     * 音质档位是独立补偿层，不覆盖用户 EQ / 音效预设，两边同时生效。 */
    private void pushEQToEngine() {
        if (!AudioEngine.AVAILABLE) return;
        for (int i = 0; i < 10; i++) {
            int v = (eqSliders[i] != null ? (eqSliders[i] != null ? eqSliders[i].getValue() : 0) : 0) + qualityEQ[i] + vocalChainEQ[i];
            AudioEngine.setEQ(i, Math.max(-12, Math.min(12, v)));
        }
    }

    /** 动态音质均衡（Bose Active EQ）：按当前音量重算补偿曲线。
     *  人耳小音量下对低频/高频不敏感 → 音量越低补得越多（最多 +4dB 低频、+3.2dB 高频），中频少补。 */
    private void recalcDynEq() {
        if (!dynEqOn || hifiOn || volumeSlider == null) { java.util.Arrays.fill(dynEq, 0); return; }
        int v = volumeSlider.getValue();
        double k = Math.max(0, 100 - v) / 100.0;   /* 音量 100 → 0；音量 0 → 1 */
        double[] shape = {1.00, 0.90, 0.80, 0.50, 0.30, 0.20, 0.30, 0.50, 0.70, 0.80};
        for (int i = 0; i < 10; i++) dynEq[i] = (int) Math.round(k * shape[i] * 4.0);
    }
    /** 重算音质补偿层 = 音质档位曲线 + 动态均衡补偿（所有 EQ 调用点自动带上动态补偿；HiFi 直通时保持 0） */
    private void refreshQualityEq() {
        if (hifiOn) { java.util.Arrays.fill(qualityEQ, 0); return; }
        for (int i = 0; i < 10; i++) qualityEQ[i] = QUALITY_EQ[qualityIndex][i] + dynEq[i];
    }

    /** 应用音质档位：只更新补偿曲线并重发 EQ，不碰滑块（用户 EQ 保持不变） */
    private void applyQuality(int q, boolean notify) {
        if (q < 0 || q >= QUALITY_NAMES.length) return;
        qualityIndex = q;
        /* 臻境：开启 C 引擎超解析（高频重建 + 瞬态恢复）；其他档关闭。与 HiFi 直通互斥 */
        if (AudioEngine.AVAILABLE) AudioEngine.setSuperRes(q == 4 ? 1 : 0);
        refreshQualityEq();   /* 音质曲线 + 动态均衡补偿 合并进补偿层 */
        pushEQToEngine();
        if (qualityBtn != null) qualityBtn.setText(qualityAuto ? "音质 自动" : "音质 " + QUALITY_NAMES[q]);
        if (notify) {
            String desc = q == 4 ? "DSP 超解析 + 24bit 输出链路：高频重建 + 瞬态恢复，mp3 也能听出无损的空气感"
                    : (q == 3 ? "无损直通，原汁原味" : (q == 2 ? "超清，轻高频补偿" : (q == 1 ? "高品质，中高频补偿" : "重补偿，适合 128k mp3")));
            statusLabel.setText("音质已切换：" + QUALITY_NAMES[q] + "（" + desc + "，可与音效模式叠加）");
        }
    }

    /* ---------- 专辑封面 ---------- */
    private void loadCover(Song s) {
        Image img = CoverLoader.coverFor(s);
        coverPanel.setCover(img);
        if (bottomCover != null) bottomCover.setCover(img);
        /* 本地无封面 → 自动联网爬取专辑图（异步，不卡界面） */
        if (img == null) CoverFetcher.fetchAsync(s, () -> {
            Image got = CoverLoader.coverFor(s);
            coverPanel.setCover(got);
            if (bottomCover != null) bottomCover.setCover(got);
            refreshNpCover();
            refreshMiniPlayer();   /* 封面爬取完成后刷新迷你悬浮窗 */
        });
        refreshNpCover();
    }

    /** 沉浸式页打开时刷新封面/歌名；无封面时自动联网爬取，完成后刷新大封面 */
    private void refreshNpCover() {
        if (!immersive || npCover == null) return;
        Song s = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        if (s != null) {
            Image img = CoverLoader.coverFor(s);
            npCover.setCover(img);
            if (npTitle != null) npTitle.setText(s.display());
            if (img == null) {
                CoverFetcher.fetchAsync(s, () -> {
                    if (immersive && npCover != null) {
                        npCover.setCover(CoverLoader.coverFor(s));
                    }
                });
            }
        }
    }

    /** 构建沉浸式大播放页：暗色底 + 大封面 + 大歌词 + 三个 AI 按钮 */
    private JComponent buildImmersive() {
        /* 兜底：启动恢复时如果没加载成功，这里再补一次 */
        if (npWallpaper == null && (npWallpaperPathStr == null || npWallpaperPathStr.isEmpty())) {
            npWallpaperPathStr = new java.io.File(USER_DIR, "wallpaper.png").getAbsolutePath();
        }
        if (npWallpaper == null && npWallpaperPathStr != null && !npWallpaperPathStr.isEmpty()) {
            java.io.File wf = new java.io.File(npWallpaperPathStr);
            if (wf.exists()) {
                npWallpaper = new javax.swing.ImageIcon(npWallpaperPathStr).getImage();
            }
        }
        JPanel root = new JPanel(new BorderLayout(0, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                if (npWallpaper != null) {
                    /* 自定义壁纸：保持宽高比居中铺满 + 半透明暗化保证歌词可读 */
                    int w = getWidth(), h = getHeight();
                    int iw = npWallpaper.getWidth(null), ih = npWallpaper.getHeight(null);
                    if (iw > 0 && ih > 0) {
                        double scale = Math.max((double) w / iw, (double) h / ih);
                        int dw = (int) (iw * scale), dh = (int) (ih * scale);
                        g2.drawImage(npWallpaper, (w - dw) / 2, (h - dh) / 2, dw, dh, null);
                        g2.setPaint(new Color(0, 0, 0, 132));
                        g2.fillRect(0, 0, w, h);
                    }
                } else {
                    g2.setPaint(new GradientPaint(0, 0, new Color(0x13, 0x17, 0x22), 0, getHeight(), new Color(0x1E, 0x26, 0x38)));
                    g2.fillRect(0, 0, getWidth(), getHeight());
                }
                g2.dispose();
            }
        };
        root.setOpaque(true);

        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        JPanel topLeft = new JPanel(new java.awt.FlowLayout(FlowLayout.LEFT, 10, 0));
        topLeft.setOpaque(false);
        JButton collapse = new FlatTextButton("∨ 收起", Color.WHITE);
        collapse.setToolTipText("返回普通界面");
        collapse.addActionListener(e -> toggleImmersive());
        topLeft.add(collapse);
        /* 4.0.1：壁纸 + 频谱开关（挨着「收起」，方便随手调） */
        npWallBtn = new FlatTextButton("壁纸", Color.WHITE);
        npWallBtn.setToolTipText("大播放页壁纸：点击选择图片，菜单可移除");
        npWallBtn.addActionListener(e -> chooseNpWallpaper(npWallBtn));
        topLeft.add(npWallBtn);
        npSpecBtn = new FlatTextButton("频谱", Color.WHITE);
        npSpecBtn.setToolTipText("开关频谱跳动条（不想看就关掉）");
        npSpecBtn.addActionListener(e -> {
            npSpecOn = !npSpecOn;
            updateNpSpectrumVisible();
            refreshNpSpecBtn();
            saveState();
        });
        refreshNpSpecBtn();
        topLeft.add(npSpecBtn);
        /* 全屏按钮移到右侧：与左侧「收起」对称，歌名才能真正整窗居中 */
        JButton full = new FlatTextButton("全屏", Color.WHITE);
        full.setToolTipText("全屏 / 退出全屏");
        full.addActionListener(e -> toggleFullscreen());
        npFullBtn = full;
        top.add(topLeft, BorderLayout.WEST);
        JPanel topRight = new JPanel(new java.awt.FlowLayout(FlowLayout.RIGHT, 10, 0));
        topRight.setOpaque(false);
        topRight.add(full);
        top.add(topRight, BorderLayout.EAST);
        Song s = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        npTitle = new JLabel(s != null ? s.display() : "", SwingConstants.CENTER);
        npTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 16));
        npTitle.setForeground(Color.WHITE);
        top.add(npTitle, BorderLayout.CENTER);
        root.add(top, BorderLayout.NORTH);

        JPanel mid = new JPanel(new GridBagLayout());
        mid.setOpaque(false);
        GridBagConstraints gc = new GridBagConstraints();
        gc.gridx = 0;
        gc.weightx = 1.0;
        npCover = new CoverPanel();
        npCover.setPreferredSize(new Dimension(160, 160));
        npCover.setMinimumSize(new Dimension(160, 160));
        npCover.setMaximumSize(new Dimension(160, 160));
        gc.gridy = 0;
        mid.add(npCover, gc);

        gc.gridy = 1;
        gc.insets = new Insets(12, 10, 0, 10);
        npBpm = new JLabel("BPM --", SwingConstants.CENTER);
        npBpm.setFont(new Font("Microsoft YaHei", Font.BOLD, 15));
        npBpm.setForeground(new Color(0xFF, 0xC9, 0x40));
        mid.add(npBpm, gc);

        gc.gridy = 2;
        gc.insets = new Insets(6, 10, 0, 10);
        gc.fill = GridBagConstraints.HORIZONTAL;   /* 撑满宽度：JPanel 默认宽度 0，不撑满就不可见 */
        gc.weighty = 0.35;                        /* 歌词区弹性适中：多显示几行歌词，位置不过分下移 */
        npKtvLrc = new NpScrollLrc();   /* 滚动歌词：当前句大字逐字高亮 + 上一句/下一句灰字 + KTV 逐句评分 */
        /* 立即同步当前歌词（可能切歌时面板还没建，进大播放页后要补数据） */
        java.util.List<LrcLine> tmpLines = new java.util.ArrayList<>();
        for (int i = 0; i < lrcModel.size(); i++) tmpLines.add(lrcModel.get(i));
        npKtvLrc.setLines(tmpLines, new java.util.ArrayList<>(transLines));
        mid.add(npKtvLrc, gc);

        /* 2.0 专业频谱分析器：64 段对数频谱 + 峰值保持；KTV 唱歌时叠加实时音高曲线 */
        gc.gridy = 3;
        gc.insets = new Insets(8, 10, 0, 10);
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.weighty = 0.10;   /* 频谱压扁：把空间让给歌词 */
        spectrumPanel = new SpectrumPanel();
        mid.add(spectrumPanel, gc);
        updateNpSpectrumVisible();   /* 4.0.1：频谱开关 + KTV 模式叠加决定可见性 */

        /* KTV 评分面板（纯伴奏模式显示：评分条 + 音高 + 状态 + 评级） */
        gc.gridy = 5;
        gc.insets = new Insets(10, 10, 0, 10);
        gc.fill = GridBagConstraints.HORIZONTAL;   /* 撑满宽度，否则 JPanel 窄条不可见 */
        gc.weighty = 0.16;                         /* 防压扁 */
        ktvBox = new JPanel();
        ktvBox.setOpaque(false);
        ktvBox.setLayout(new BoxLayout(ktvBox, BoxLayout.Y_AXIS));
        /* 伴唱导唱值持有者（隐藏，由底部「伴唱」按钮弹出的竖滑杆控制） */
        ktvGuide = new javax.swing.JSlider(0, 100, 0);
        ktvGuide.setOpaque(false);
        ktvGuide.addChangeListener(e -> {
            if (ktvGuideValL != null) ktvGuideValL.setText(ktvGuide.getValue() + "%");
            if (ktvGuideTimer != null) { ktvGuideTimer.stop(); ktvGuideTimer = null; }
            ktvGuideTimer = new javax.swing.Timer(600, ev -> { ktvGuideTimer = null; mixGuide(s, ktvGuide.getValue()); });
            ktvGuideTimer.setRepeats(false);
            ktvGuideTimer.start();
        });
        ktvGuideValL = new JLabel("0%", SwingConstants.CENTER);
        ktvGuideValL.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        ktvGuideValL.setForeground(new Color(0xFF, 0xD1, 0x66));
        ktvJump = new KtvJumpBar();   /* KTV 音高律动条：一排跳动长方形 */
        ktvBox.add(ktvJump);   /* 动条紧贴歌词下方：KTV 模式隐藏频谱后直接挨着本句评分 */
        ktvBox.add(Box.createVerticalStrut(4));
        ktvPitchL = new JLabel(" ", SwingConstants.CENTER);
        ktvPitchL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        ktvPitchL.setForeground(new Color(0x9A, 0xC8, 0xFF));
        ktvPitchL.setAlignmentX(Component.CENTER_ALIGNMENT);
        ktvBox.add(ktvPitchL);
        ktvBox.add(Box.createVerticalStrut(2));
        ktvStatusL = new JLabel(" ", SwingConstants.CENTER);
        ktvStatusL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        ktvStatusL.setForeground(new Color(0x8A, 0x93, 0xA6));
        ktvStatusL.setAlignmentX(Component.CENTER_ALIGNMENT);
        ktvBox.add(ktvStatusL);
        ktvBox.add(Box.createVerticalStrut(4));
        ktvGradeL = new JLabel(" ", SwingConstants.CENTER);
        ktvGradeL.setFont(new Font("Microsoft YaHei", Font.BOLD, 22));
        ktvGradeL.setForeground(new Color(0xFF, 0xD1, 0x66));
        ktvGradeL.setAlignmentX(Component.CENTER_ALIGNMENT);
        ktvBox.add(ktvGradeL);
        ktvBox.add(Box.createVerticalStrut(6));
        /* 专业 KTV 功能行：单句循环练唱 + 唱完录音回放 */
        JPanel ktvFnRow = new JPanel();
        ktvFnRow.setOpaque(false);
        ktvFnRow.setLayout(new java.awt.FlowLayout(FlowLayout.CENTER, 10, 0));
        ktvPracticeBtn = new RoundedButton("练唱", C_PANEL2);
        ktvPracticeBtn.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        ktvPracticeBtn.addActionListener(e -> toggleKtvPractice());
        ktvFnRow.add(ktvPracticeBtn);
        ktvRecBtn = new RoundedButton("回放", C_PANEL2);
        ktvRecBtn.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        ktvRecBtn.setEnabled(false);
        ktvRecBtn.addActionListener(e -> toggleKtvPlayback());
        ktvFnRow.add(ktvRecBtn);
        ktvExportBtn = new RoundedButton("导出", C_PANEL2);
        ktvExportBtn.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        ktvExportBtn.setEnabled(false);
        ktvExportBtn.setToolTipText("把这一遍演唱（人声+伴奏）混音导出成 WAV 作品");
        ktvExportBtn.addActionListener(e -> exportKtvWork());
        ktvFnRow.add(ktvExportBtn);
        ktvFnRow.setAlignmentX(Component.CENTER_ALIGNMENT);
        ktvBox.add(ktvFnRow);
        ktvBox.setVisible(false);
        mid.add(ktvBox, gc);

        /* 弹簧顶在下方：把封面+歌词整体顶到上半屏 */
        gc.gridy = 6;
        gc.insets = new Insets(0, 0, 0, 0);
        gc.weighty = 1.0;
        mid.add(new javax.swing.Box.Filler(new Dimension(0,0), new Dimension(0,0), new Dimension(0, Short.MAX_VALUE)), gc);
        root.add(mid, BorderLayout.CENTER);

        JPanel bot = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 12));
        bot.setOpaque(false);
        /* 播放控制：上一首 / 暂停 / 下一首 */
        RoundIconButton npPrev = new RoundIconButton(RoundIconButton.IconType.PREV, "上一首");
        npPrev.addActionListener(e -> prev());
        npPlayBtn = new RoundIconButton(RoundIconButton.IconType.PAUSE, "播放/暂停");
        npPlayBtn.addActionListener(e -> { togglePlayPause(); refreshNpButtons(); });
        RoundIconButton npNext = new RoundIconButton(RoundIconButton.IconType.NEXT, "下一首");
        npNext.addActionListener(e -> next());
        bot.add(npPrev);
        bot.add(npPlayBtn);
        bot.add(npNext);
        npSep = new javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL);
        bot.add(npSep);
        npVocalBtn = new RoundedButton("AI人声", Theme.col(0xF0F4F2, 0x2A3244));
        npInstBtn = new RoundedButton("不插电", Theme.col(0xF0F4F2, 0x2A3244));
        npKaraBtn = new RoundedButton("KTV模式", Theme.col(0xF0F4F2, 0x2A3244));
        for (RoundedButton b : new RoundedButton[]{npVocalBtn, npInstBtn, npKaraBtn}) {
            b.setPreferredSize(new Dimension(120, 38));
            bot.add(b);
        }
        npVocalBtn.addActionListener(e -> { toggleVocalMode(); refreshNpButtons(); });
        npInstBtn.addActionListener(e -> { toggleInstrumentalMode(); refreshNpButtons(); });
        npKaraBtn.addActionListener(e -> { npToggleKtv(); refreshNpButtons(); });
        /* 4.0.1 beta-①：录音棚（跟 KTV 模式一排；点隐藏也一起藏） */
        npStudioBtn = new RoundedButton("录音棚", Theme.col(0xF0F4F2, 0x2A3244));
        npStudioBtn.setPreferredSize(new Dimension(120, 38));
        npStudioBtn.setToolTipText("翻唱录音棚：跟伴奏唱一遍 → 实时评分 → 自动存作品；作品可回放/导出 MP3");
        npStudioBtn.addActionListener(e -> openStudioDialog());
        bot.add(npStudioBtn);
        /* KTV 机风格：伴唱 / 音量 / 变调 / 重唱 / 麦克风 小按钮（点一下弹出对应面板） */
        bot.add(Box.createHorizontalStrut(6));
        npGuideBtn = new RoundedButton("伴唱", Theme.col(0xF0F4F2, 0x2A3244));
        npVolBtn = new RoundedButton("音量", Theme.col(0xF0F4F2, 0x2A3244));
        npTpBtn = new RoundedButton("变调", Theme.col(0xF0F4F2, 0x2A3244));
        npRestartBtn = new RoundedButton("重唱", Theme.col(0xF0F4F2, 0x2A3244));
        npMicBtn = new RoundedButton("麦克风", Theme.col(0xF0F4F2, 0x2A3244));
        for (RoundedButton b : new RoundedButton[]{npGuideBtn, npVolBtn, npTpBtn, npRestartBtn, npMicBtn}) {
            b.setPreferredSize(new Dimension(88, 38));
            bot.add(b);
        }
        npGuideBtn.addActionListener(e -> showNpSliderPopup(npGuideBtn, false, s));
        npVolBtn.addActionListener(e -> showNpSliderPopup(npVolBtn, true, s));
        npTpBtn.addActionListener(e -> showTransposePopup(npTpBtn, s));
        npRestartBtn.addActionListener(e -> restartSong());
        npMicBtn.addActionListener(e -> showMicPopup(npMicBtn));
        /* 4.0.1：隐藏/模式——收起模式按钮行，播放控制自动居中 */
        npHideBtn = new RoundedButton("隐藏", Theme.col(0xF0F4F2, 0x2A3244));
        npHideBtn.setPreferredSize(new Dimension(88, 38));
        npHideBtn.setToolTipText("隐藏 AI人声/不插电/KTV模式/录音棚/伴唱等模式按钮；隐藏后播放控制自动居中（再点恢复）");
        npHideBtn.addActionListener(e -> toggleNpModeRow());
        bot.add(npHideBtn);
        applyNpModeRow();   /* 应用启动时恢复的隐藏状态 */
        root.add(bot, BorderLayout.SOUTH);

        refreshNpCover();
        refreshNpButtons();
        updateNpLyric(lrcCurIdx);
        return root;
    }

    /** 4.0.1：切换模式按钮行隐藏状态（隐藏→播放控制居中；记忆到配置） */
    private void toggleNpModeRow() {
        npModeRowHidden = !npModeRowHidden;
        applyNpModeRow();
        saveState();
    }

    /** 4.0.1：应用模式按钮行隐藏状态：分隔线+8 个模式按钮一起收放，播放控制自然居中 */
    private void applyNpModeRow() {
        if (npSep != null) npSep.setVisible(!npModeRowHidden);
        for (RoundedButton b : new RoundedButton[]{npVocalBtn, npInstBtn, npKaraBtn, npStudioBtn, npGuideBtn, npVolBtn, npTpBtn, npRestartBtn, npMicBtn}) {
            if (b != null) b.setVisible(!npModeRowHidden);
        }
        if (npHideBtn != null) npHideBtn.setText(npModeRowHidden ? "模式" : "隐藏");
        java.awt.Container p = npPlayBtn != null ? npPlayBtn.getParent() : null;
        if (p != null) { p.revalidate(); p.repaint(); }
    }

    /** 普通界面 <-> 沉浸式大播放页 切换 */
    private void toggleImmersive() {
        if (!immersive) {
            immersivePanel = buildImmersive();
            frame.remove(topWrap); frame.remove(normalCenter); frame.remove(normalBottom);
            frame.add(immersivePanel, BorderLayout.CENTER);
            immersive = true;
            refreshNpCover();
            refreshNpButtons();
            Song cs = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
            refreshNpBpm(cs);
        } else {
            /* 全屏状态收起：先把窗口复原成普通有边框，否则无边框会带到主界面 */
            if (fullscreenOn) {
                fullscreenOn = false;
                frame.dispose();
                frame.setUndecorated(false);
                if (preFullBounds != null) frame.setBounds(preFullBounds);
                else { frame.setExtendedState(JFrame.NORMAL); frame.setSize(1280, 800); }
                frame.setVisible(true);
                if (npFullBtn != null) npFullBtn.setText("全屏");
            }
            closeKtv();   /* 收起播放页时退出 KTV 评分 */
            npKaraOn = false;          /* 大播放页 KTV 独立开关复位，不碰正常页纯伴奏 */
            ktvMode = karaMode;
            frame.remove(immersivePanel);
            frame.add(topWrap, BorderLayout.NORTH);
            frame.add(normalCenter, BorderLayout.CENTER);
            frame.add(normalBottom, BorderLayout.SOUTH);
            immersive = false;
            immersivePanel = null;
            npCover = null; npLrcList = null; npLrcModel = null; npTitle = null; npLrcNow = null; npLrcTrans = null; npLrcNext = null; npPlayBtn = null;
            npVocalBtn = npInstBtn = npKaraBtn = null;
            npGuideBtn = npVolBtn = npTpBtn = npRestartBtn = npMicBtn = null;
        }
        frame.revalidate();
        frame.repaint();
    }

    /** 4.0.1：悬停菜单栏展开/收起（高度折叠，无动画噪音） */
    private void showMenuBar() {
        if (menuBarShown || menuBarContainer == null) return;
        menuBarShown = true;
        menuBarContainer.setPreferredSize(new Dimension(0, 26));
        menuBarContainer.revalidate();
        menuBarContainer.repaint();
    }
    private void hideMenuBar() {
        if (!menuBarShown || menuBarContainer == null) return;
        menuBarShown = false;
        menuBarContainer.setPreferredSize(new Dimension(0, 0));
        menuBarContainer.revalidate();
    }

    /** 沉浸页全屏切换：无边框铺满屏幕，再点恢复原窗口 */
    private void toggleFullscreen() {
        try {
            if (!immersive) return;   /* 只在播放页里全屏 */
            if (fullscreenOn) {
                frame.dispose();
                frame.setUndecorated(false);
                if (preFullBounds != null) frame.setBounds(preFullBounds);
                else { frame.setExtendedState(JFrame.NORMAL); frame.setSize(1280, 800); }
                fullscreenOn = false;
            } else {
                preFullBounds = frame.getBounds();
                frame.dispose();
                frame.setUndecorated(true);
                frame.setExtendedState(JFrame.MAXIMIZED_BOTH);   /* 无边框 + 最大化 = 全屏 */
                fullscreenOn = true;
            }
            frame.setVisible(true);
            if (npFullBtn != null) npFullBtn.setText(fullscreenOn ? "退出全屏" : "全屏");
        } catch (Throwable ignored) {
            try { frame.setUndecorated(false); frame.setVisible(true); } catch (Throwable ignored2) {}
        }
    }

    private int ktvTranspose = 0;   /* 当前变调半音（0=原调，-12~+12） */
    /* ==================== 4.4：变速不变调（倍速 0.5×–2.0×，ffmpeg atempo 生成缓存） ==================== */
    private volatile double playSpeed = 1.0;        /* 当前倍速设置（1.0=原速） */
    private volatile double activeSpeedRate = 1.0;  /* 当前正在播的文件对应的倍速（歌词/进度换算用） */
    private RoundedButton speedBtn;
    private volatile boolean speedBusy = false;     /* 正在生成某个倍速缓存 */
    private volatile double pendingSpeed = -1;      /* 生成中又点了别的倍速 → 排队 */
    private static final double[] SPEED_RATES = {0.5, 0.75, 0.9, 1.0, 1.1, 1.25, 1.5, 1.75, 2.0};

    private static String speedLabel(double r) {
        if (Math.abs(r - Math.rint(r)) < 0.001) return (int) Math.rint(r) + ".0×";
        return r + "×";
    }

    private void refreshSpeedBtn() {
        if (speedBtn != null) {
            speedBtn.setText("倍速 " + speedLabel(playSpeed));
            speedBtn.repaint();
        }
    }

    /** 切去 AI人声 / 不插电 / 纯伴奏 / 变调 等模式时，倍速自动回 1.0×（那些模式播的是各自的缓存文件） */
    private void cancelSpeedForMode() {
        if (playSpeed != 1.0 || activeSpeedRate != 1.0) {
            playSpeed = 1.0;
            activeSpeedRate = 1.0;
            refreshSpeedBtn();
        }
    }

    /** 倍速弹窗：0.5× / 0.75× / 0.9× / 1.0× / 1.1× / 1.25× / 1.5× / 1.75× / 2.0× */
    private void showSpeedPopup(Component invoker) {
        JPopupMenu menu = new JPopupMenu();
        for (double r : SPEED_RATES) {
            final double rr = r;
            JCheckBoxMenuItem it = new JCheckBoxMenuItem(speedLabel(rr), Math.abs(playSpeed - rr) < 0.001);
            it.addActionListener(e -> applySpeed(rr));
            menu.add(it);
        }
        menu.show(invoker, 0, -menu.getPreferredSize().height - 8);
    }

    /** 应用倍速：音高不变，保持当前播放进度（按时间轴换算） */
    private void applySpeed(double rate) {
        if (rate < 0.5) rate = 0.5;
        if (rate > 2.0) rate = 2.0;
        if (Math.abs(rate - playSpeed) < 0.001) { statusLabel.setText("当前倍速：" + speedLabel(rate)); return; }
        if (ktvTranspose != 0) { statusLabel.setText("变调开着时不能用倍速：先把变调归零"); return; }
        if (vocalMode || instMode || karaMode || ktvMode) { statusLabel.setText("AI人声/不插电/纯伴奏模式里暂不支持倍速，先切回原曲"); return; }
        Song cur = currentSongOrNull();
        double oldRate = playSpeed;
        playSpeed = rate;
        refreshSpeedBtn();
        saveState();
        if (cur == null) return;
        if (rate == 1.0) {
            if (activeSpeedRate != 1.0) {
                long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
                long origPos = pos > 0 ? (long)(pos * activeSpeedRate) : pos;
                playOriginalAt(cur, origPos, "已恢复原速 1.0×");
            } else {
                statusLabel.setText("已恢复原速 1.0×");
            }
            return;
        }
        long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
        long origPos = pos > 0 ? (long)(pos * activeSpeedRate) : pos;   /* 换到原曲时间轴 */
        startSpeedPlay(cur, rate, origPos, playGen);
    }

    /** 切回原速原文件并保持进度（原文件是 wav 直放，其它格式播转码缓存 wav） */
    private void playOriginalAt(Song s, long posMs, String msg) {
        if (!AudioEngine.AVAILABLE) return;
        String origPath = "wav".equalsIgnoreCase(s.format) ? s.path : cacheName(s.path);
        File f = new File(origPath);
        activeSpeedRate = 1.0;
        if (!f.exists()) { playAt(currentIndex); if (posMs > 0) seekAfterPlay(posMs); statusLabel.setText(msg); return; }
        modeSwitching = true;
        modeSwitchStart = System.currentTimeMillis();
        int r = AudioEngine.play(origPath);
        if (r != 0) {
            playFailed = true;
            modeSwitching = false;
            statusLabel.setText("恢复原速失败：" + AudioEngine.errMsg(r));
            return;
        }
        currentPlayingPath = origPath;
        if (posMs > 0) seekAfterPlay(posMs);
        applyVolume();
        AudioEngine.setBalance(balanceSlider.getValue());
        for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();
        statusLabel.setText(msg);
    }

    /** 生成/播放某首歌的倍速版：ffmpeg atempo（变速不变调）→ 缓存 wav → 从原曲时间轴 origPosMs 换算后续播 */
    private void startSpeedPlay(final Song s, final double rate, final long origPosMs, final int gen) {
        if (s == null) return;
        if (speedBusy) { pendingSpeed = rate; statusLabel.setText("上一个倍速还在生成，完成后自动应用"); return; }
        final File src = new File(s.path);
        if (!src.exists()) { statusLabel.setText("找不到音频文件"); return; }
        final File out = new File(VOCAL_DIR + "\\speed_v1_" + md5Hex(s.path) + "_" + Math.round(rate * 100) + ".wav");
        if (out.exists() && out.length() > 1024) {
            long target = origPosMs > 0 ? (long)(origPosMs / rate) : origPosMs;
            playGeneratedMix(out, target, "倍速 " + speedLabel(rate) + "（音高不变）：" + s.display(), gen);
            activeSpeedRate = rate;
            return;
        }
        final String ff = ffmpegPath();
        if (ff == null) { statusLabel.setText("ffmpeg 不可用，无法变速"); playSpeed = 1.0; refreshSpeedBtn(); return; }
        speedBusy = true;
        transcoding = true;   /* 生成期间禁止 tick 把 st=0 当「播完」自动切歌（同转码保护） */
        statusLabel.setText("正在生成 " + speedLabel(rate) + " 变速版（首次要等几秒，之后秒切）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    new File(VOCAL_DIR).mkdirs();
                    ProcessBuilder pb = new ProcessBuilder(ff, "-y", "-i", src.getAbsolutePath(),
                            "-filter:a", "atempo=" + rate, "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", out.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    readAll(p.getInputStream());
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                speedBusy = false;
                transcoding = false;
                int code;
                try { code = get(); } catch (Exception e) { code = -99; }
                /* 排队中的新倍速优先：直接对当前歌重来（命中缓存就秒播） */
                double pd = pendingSpeed;
                pendingSpeed = -1;
                if (pd > 0 && code == 0 && out.exists()) {
                    playSpeed = pd;
                    refreshSpeedBtn();
                    saveState();
                    Song cur = currentSongOrNull();
                    if (cur != null && Math.abs(pd - 1.0) > 0.001) {
                        startSpeedPlay(cur, pd, -1, playGen);
                    } else if (cur != null) {
                        playAt(currentIndex);
                    }
                    return;
                }
                if (code == 0 && out.exists()) {
                    if (gen == playGen && Math.abs(playSpeed - rate) < 0.001) {
                        long livePos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
                        long orig = livePos > 0 ? (long)(livePos * activeSpeedRate) : -1;
                        long target = orig > 0 ? (long)(orig / rate) : -1;
                        playGeneratedMix(out, target, "倍速 " + speedLabel(rate) + "（音高不变）：" + s.display(), gen);
                        activeSpeedRate = rate;
                        opLog("倍速生成并播放：" + s.display() + " " + speedLabel(rate));
                    } else if (gen != playGen && playSpeed != 1.0) {
                        /* 生成期间已经切到别的歌：给当前歌重新来（同一倍速）；若倍速变了按新倍速 */
                        Song cur = currentSongOrNull();
                        if (cur != null) startSpeedPlay(cur, playSpeed, -1, playGen);
                    }
                } else if (gen == playGen) {
                    statusLabel.setText("变速生成失败，保持原速播放");
                    playSpeed = 1.0;
                    refreshSpeedBtn();
                    playAt(currentIndex);   /* 用原速重新起播当前歌，避免 tick 误判播完连跳 */
                }
            }
        }.execute();
    }

    private double[] ktvRefBase;    /* 原始参考旋律（变调前，用于变调时按比例平移） */
    private javax.swing.Timer ktvTransposeTimer;   /* 变调防抖 */
    private JPopupMenu transposePop;   /* 4.0.1：当前打开的变调弹窗（切歌时自动收起，防残留误导） */

    /** KTV 变调弹窗：竖滑杆 -12~+12 半音，防抖后调 karaTranspose */
    private void showTransposePopup(final RoundedButton invoker, final Song s) {
        debugLog("[变调] 弹窗打开 s=" + (s == null ? "null" : s.title) + " currentIndex=" + currentIndex + " songs.size=" + songs.size());
        final JPopupMenu pop = new JPopupMenu();
        transposePop = pop;   /* 4.0.1：记录弹窗，切歌时收起 */
        pop.setOpaque(false);
        pop.setBackground(new Color(0, 0, 0, 0));              /* V4.0.1：容器本身透明，去外层直角壳 */
        pop.setBorder(javax.swing.BorderFactory.createEmptyBorder());
        pop.setLightWeightPopupEnabled(true);                  /* 强制 lightweight，圆角外区域透出主窗 */
        JPanel p = new JPanel();
        p.setOpaque(false);
        /* V4.0.1：变调弹窗圆角化 —— 圆角背景 + 圆角描边 */
        p.setBorder(javax.swing.BorderFactory.createCompoundBorder(
                new RoundedBgBorder(14, Theme.col(0xCCD4D8, 0x3A445A)),
                javax.swing.BorderFactory.createEmptyBorder(10, 10, 10, 10)));
        p.setBackground(Theme.col(0xF0F4F2, 0x1E2638));   /* RoundedBgBorder 用它画圆角背景 */
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        final JLabel valL = new JLabel((ktvTranspose > 0 ? "+" : "") + ktvTranspose + " key", SwingConstants.CENTER);
        valL.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        valL.setForeground(new Color(0xFF, 0xD1, 0x66));
        valL.setAlignmentX(Component.CENTER_ALIGNMENT);
        final JSlider tp = new JSlider(javax.swing.SwingConstants.VERTICAL, -12, 12, ktvTranspose);
        tp.setOpaque(false);
        tp.setUI(new RoundSliderUI(tp));   /* V4.0.1：圆角轨道 + 圆形滑块 */
        tp.setPreferredSize(new Dimension(40, 150));
        tp.setAlignmentX(Component.CENTER_ALIGNMENT);
        tp.addChangeListener(e -> {
            int v = tp.getValue();
            valL.setText((v > 0 ? "+" : "") + v + " key");
            if (tp.getValueIsAdjusting()) return;
            ktvTranspose = v;
            /* 后台异步 ffmpeg 转码：不打断播放、不卡 UI，生成完无缝切换 */
            Song cur = currentSongOrNull();
            if (ktvTransposeTimer != null) { ktvTransposeTimer.stop(); ktvTransposeTimer = null; }
            ktvTransposeTimer = new javax.swing.Timer(600, ev -> { ktvTransposeTimer = null; karaTranspose(cur, v); });
            ktvTransposeTimer.setRepeats(false);
            ktvTransposeTimer.start();
        });
        JLabel tip = new JLabel("男调女调一键切", SwingConstants.CENTER);
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        tip.setForeground(new Color(0x8A, 0x93, 0xA6));
        tip.setAlignmentX(Component.CENTER_ALIGNMENT);
        p.add(Box.createVerticalStrut(8));
        p.add(valL);
        p.add(Box.createVerticalStrut(4));
        p.add(tp);
        p.add(tip);
        p.add(Box.createVerticalStrut(6));
        pop.add(p);
        pop.show(invoker, 0, -pop.getPreferredSize().height - 8);
    }

    /** 变调入口：KTV 模式变伴奏（带导唱），正常听歌变原曲（互不干扰） */
    private void karaTranspose(final Song s, final int semis) {
        /* 4.0.1：变调始终作用于"当前正在播放的歌"——弹窗持有的是打开时的快照，切歌后继续用旧歌会导致跳歌 */
        Song target = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : s;
        debugLog("[变调] karaTranspose semis=" + semis + " 快照=" + (s == null ? "null" : s.title) + " target=" + (target == null ? "null" : target.title)
                + " ktvMode=" + ktvMode + " busy=" + transposeBusy);
        if (target == null) return;
        if (semis != 0) cancelSpeedForMode();   /* 4.4：变调时倍速自动回 1.0× */
        ktvTranspose = semis;
        if (transposeBusy) {
            /* 4.0.1：生成中再次点击 → 排队，完成后自动应用（不再静默忽略导致"点了没变"） */
            pendingTranspose = semis;
            debugLog("[变调] busy中排队 pending=" + semis);
            statusLabel.setText("上一个变调还在生成，完成后自动应用新变调");
            return;
        }
        if (ktvMode) {
            int gv = (ktvGuide != null) ? ktvGuide.getValue() : 0;   /* 变调时保留当前导唱比例 */
            playKtvMix(target, semis, gv);
        } else {
            playNormalTranspose(target, semis);
        }
    }

    /** 正常听歌变调：对原曲变调（保持时长），KTV 不参与 */
    private void playNormalTranspose(final Song s, final int semis) {
        final int gen = playGen;   /* 4.0.1：捕获发起时世代，异步生成完成后凭它判断是否已被新切歌取代 */
        final File src = new File(s.path);
        if (!src.exists()) { statusLabel.setText("找不到音频文件"); return; }
        if (semis == 0) {
            /* 4.0.1：当前正放的是变调版（kara_norm_v2_）→ 重播当前歌原调并同位置续播；否则直接提示已恢复 */
            String cp = currentPlayingPath;
            if (cp != null && cp.contains("kara_norm_v2_") && AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                long pos = AudioEngine.getPosition();
                playAt(currentIndex);   /* ktvTranspose 已是 0，playAt 播原曲/转码版，不再变调 */
                seekAfterPlay(pos);
                return;
            }
            /* 4.0.1：正在播放原歌时直接提示恢复原调，不重播（重播同文件可能触发播放失败链导致跳歌） */
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                statusLabel.setText("已恢复原调");
                return;
            }
            long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
            playGeneratedMix(src, pos, "已恢复原调", gen);
            return;
        }
        final File out = new File(VOCAL_DIR + "\\kara_norm_v2_" + md5Hex(s.path) + "_" + semis + ".wav");
        final double f = Math.pow(2.0, semis / 12.0);
        if (out.exists()) {
            long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
            playGeneratedMix(out, pos, "已变调：" + (semis > 0 ? "+" : "") + semis + " 半音", gen);
            return;
        }
        final String ff = ffmpegPath();
        debugLog("[变调] ffmpegPath=" + ff);
        if (ff == null) { statusLabel.setText("ffmpeg 不可用，无法变调"); return; }
        if (transposeBusy) { statusLabel.setText("上一个变调还在生成，稍等片刻"); return; }
        final long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;   /* 生成前取当前位置，续播用 */
        transposeBusy = true;
        statusLabel.setText("正在生成变调（" + (semis > 0 ? "+" : "") + semis + " 半音）…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    int sr0 = probeSampleRate(ff, src.getAbsolutePath());
                    ProcessBuilder pb = new ProcessBuilder(ff, "-y", "-i", src.getAbsolutePath(),
                            "-af", String.format("asetrate=%d*%.6f,aresample=44100,atempo=%.6f", sr0, f, 1.0 / f),
                            "-ar", "44100", "-ac", "2", out.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    byte[] tmp = new byte[8192];
                    java.io.InputStream is = p.getInputStream();
                    StringBuilder sb = new StringBuilder();
                    int n;
                    while ((n = is.read(tmp)) > 0) { sb.append(new String(tmp, 0, n, "UTF-8")); }
                    int rc = p.waitFor();
                    String tail = sb.toString();
                    if (tail.length() > 300) tail = tail.substring(tail.length() - 300);
                    debugLog("[变调] ffmpeg退出码=" + rc + " sr0=" + sr0 + " 尾部输出=[" + tail.replace("\n", " ") + "]");
                    return rc;
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                transposeBusy = false;
                try {
                    if (get() == 0 && out.exists()) {
                        /* 4.1.4：生成期间原曲一直在前进，续播位置必须在切换前实时重取，
                           不能用生成前缓存的旧 pos——否则变调版从几分钟前的位置重新开始（位置倒退/重回旧时间点） */
                        long nowPos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
                        debugLog("[变调] 生成成功 -> " + out.getName() + " 续播位置=" + nowPos + " (旧pos=" + pos + ")");
                        opLog("变调生成并播放：" + (semis > 0 ? "+" : "") + semis + " 半音");
                        playGeneratedMix(out, nowPos, "已变调：" + (semis > 0 ? "+" : "") + semis + " 半音", gen);
                    } else {
                        statusLabel.setText("变调生成失败，已保持原调");
                        opLog("变调生成失败：" + (semis > 0 ? "+" : "") + semis + " 半音");
                        debugLog("[变调] 生成失败 exit=" + (get() == 0 ? "0" : get()) + " outExists=" + out.exists());
                    }
                } catch (Exception ignored) {}
                /* 4.0.1：生成期间点过的新变调排队，完成后自动应用 */
                Integer pd = pendingTranspose;
                pendingTranspose = null;
                if (pd != null) {
                    Song cur = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
                    karaTranspose(cur, pd);
                }
            }
        }.execute();
    }

    /** 播放刚生成的变调/混音文件：切换保护 + 失败重试（文件可能正被占用，别因此误判切歌）；gen=发起时的切歌世代号，过期则丢弃不播 */
    private void playGeneratedMix(final File out, final long pos, final String okText, final int gen) {
        if (!AudioEngine.AVAILABLE) return;
        if (gen != playGen) return;   /* 4.0.1：此文件属于已过期的切歌（用户又点了下一曲），不播放，防界面与声音错位 */
        modeSwitching = true; modeSwitchStart = System.currentTimeMillis();
        if (AudioEngine.play(out.getAbsolutePath()) == 0) {
            currentPlayingPath = out.getAbsolutePath();   /* 4.0.1：记录当前播放文件 */
            debugLog("  [transpose] 播放变调/混音文件成功: " + out.getName());
            seekAfterPlay(pos);
            if (okText != null) statusLabel.setText(okText);
            return;
        }
        /* 播放失败（多半是文件句柄没释放）：保持切换保护，稍后重试一次，绝不解除保护让 tick 切歌 */
        debugLog("  [transpose] 播放新文件失败，1.2s 后重试: " + out.getName());
        statusLabel.setText("正在就绪…");
        javax.swing.Timer retry = new javax.swing.Timer(1200, e -> {
            if (gen != playGen) return;   /* 4.0.1：重试前再验世代，过期直接放弃 */
            if (AudioEngine.play(out.getAbsolutePath()) == 0) {
                currentPlayingPath = out.getAbsolutePath();   /* 4.0.1：记录当前播放文件 */
                seekAfterPlay(pos);
                if (okText != null) statusLabel.setText(okText);
            } else {
                modeSwitching = false;
                suppressAutoAdvanceUntil = System.currentTimeMillis() + 5000;   /* 5 秒内禁止自动切歌 */
                debugLog("  [transpose] 变调/混音播放失败，已抑制自动切歌 5s");
                statusLabel.setText("播放失败，已停止（不会跳歌）");
            }
        });
        retry.setRepeats(false);
        retry.start();
    }

    /** KTV 混音播放：变调(semis 半音) + 导唱(guideVal 0~100) 一步生成并续播，参考旋律同步平移 */
    private void playKtvMix(final Song s, final int semis, final int guideVal) {
        if (s == null) return;
        final int gen = playGen;   /* 4.0.1：捕获发起时世代 */
        final File kara = karaCacheFile(s);
        if (!kara.exists()) { statusLabel.setText("先分离伴奏再变调/导唱"); return; }
        final boolean hasGuide = guideVal > 0;
        if (hasGuide) {
            File vocal = vocalCacheFile(s);
            if (!vocal.exists()) {
                if (ktvStatusL != null) ktvStatusL.setText("伴唱人声需先分离：点「AI人声」跑一次再拉滑杆");
                return;
            }
        }
        final String ff = ffmpegPath();
        if (ff == null) { statusLabel.setText("ffmpeg 不可用"); return; }
        if (semis == 0 && !hasGuide) {
            /* 原调无导唱：直接播伴奏 */
            long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;
            playGeneratedMix(kara, pos, null, gen);
            if (ktvRefBase != null && ktvRef != null) System.arraycopy(ktvRefBase, 0, ktvRef, 0, ktvRefBase.length);
            statusLabel.setText("已恢复原调");
            return;
        }
        final File out = new File(VOCAL_DIR + "\\kara_mix_v2_" + md5Hex(s.path) + "_" + semis + "_" + (hasGuide ? guideVal : "b") + ".wav");
        final double f = Math.pow(2.0, semis / 12.0);
        if (out.exists()) {
            /* 缓存命中：直接播 */
            playKtvFile(out, f, semis);
            statusLabel.setText("KTV：" + (semis > 0 ? "+" : "") + semis + " 半音" + (hasGuide ? "，导唱 " + guideVal + "%" : ""));
            return;
        }
        statusLabel.setText("正在生成" + (hasGuide ? "导唱" : "变调") + "（" + (semis > 0 ? "+" : "") + semis + " 半音"
                + (hasGuide ? "，" + guideVal + "%" : "") + "）…");
        if (transposeBusy) { statusLabel.setText("上一个生成还在进行，稍等片刻"); return; }
        final long pos = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getPosition() : -1;   /* 生成前取当前位置 */
        transposeBusy = true;
        final double vol = Math.max(0.02, guideVal / 100.0);
        final File vocalFile = hasGuide ? vocalCacheFile(s) : null;
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    /* 探测源采样率：asetrate 必须按真实采样率算，否则时长会变，歌词/评分全错位 */
                    int sr0 = probeSampleRate(ff, kara.getAbsolutePath());
                    java.util.List<String> cmd = new java.util.ArrayList<String>();
                    cmd.add(ff); cmd.add("-y");
                    cmd.add("-i"); cmd.add(kara.getAbsolutePath());
                    if (vocalFile != null) { cmd.add("-i"); cmd.add(vocalFile.getAbsolutePath()); }
                    if (vocalFile != null) {
                        /* 伴奏和人声都同步变调，再按导唱比例混合。
                         * atempo 用 1/f：asetrate 提速 f 后要放慢回 1/f，时长才不变。 */
                        String fc = String.format(
                                "[0:a]asetrate=%d*%.6f,aresample=44100,atempo=%.6f[a0];"
                                + "[1:a]asetrate=%d*%.6f,aresample=44100,atempo=%.6f,volume=%.3f[g];"
                                + "[a0][g]amix=inputs=2:duration=first:dropout_transition=0",
                                sr0, f, 1.0 / f, sr0, f, 1.0 / f, vol);
                        cmd.add("-filter_complex"); cmd.add(fc);
                    } else {
                        cmd.add("-af"); cmd.add(String.format("asetrate=%d*%.6f,aresample=44100,atempo=%.6f", sr0, f, 1.0 / f));
                    }
                    cmd.add("-ar"); cmd.add("44100"); cmd.add("-ac"); cmd.add("2");
                    cmd.add(out.getAbsolutePath());
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    byte[] tmp = new byte[8192];
                    java.io.InputStream is = p.getInputStream();
                    while (is.read(tmp) > 0) {}
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                transposeBusy = false;
                try {
                    if (get() == 0 && out.exists()) {
                        playKtvFile(out, f, semis);
                        statusLabel.setText("KTV：" + (semis > 0 ? "+" : "") + semis + " 半音"
                                + (hasGuide ? "，导唱 " + guideVal + "%" : ""));
                    } else {
                        statusLabel.setText("生成失败，已保持原样");
                    }
                } catch (Exception ignored) {}
                /* 4.0.1：生成期间点过的新变调排队，完成后自动应用 */
                Integer pd = pendingTranspose;
                pendingTranspose = null;
                if (pd != null) {
                    Song cur = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
                    karaTranspose(cur, pd);
                }
            }
        }.execute();
    }

    /** 播放 KTV 混音文件并续播 + 参考旋律平移（播放失败自动重试，不解除切换保护） */
    private void playKtvFile(File out, double f, int semis) {
        if (!AudioEngine.AVAILABLE) return;
        final int gen = playGen;   /* 4.0.1：捕获发起时世代 */
        long pos = AudioEngine.getState() == 1 ? AudioEngine.getPosition() : -1;
        playGeneratedMix(out, pos, null, gen);
        if (ktvRefBase != null && ktvRef != null) {
            if (semis == 0) {
                System.arraycopy(ktvRefBase, 0, ktvRef, 0, ktvRefBase.length);
            } else {
                for (int i = 0; i < ktvRef.length; i++) {
                    double v = ktvRefBase[i] * f;
                    ktvRef[i] = v > 1500 ? 1500 : v;
                }
            }
        }
    }

    /** 找 ffmpeg.exe：环境变量 → app\bin → 安装根\bin → PATH（AppPaths.findFfmpeg 统一解析） */
    private String ffmpegPath() {
        String f = AppPaths.findFfmpeg();
        return new File(f).isFile() ? f : null;
    }

    /** ffprobe 探测音频采样率 */
    private int probeSampleRate(String ffmpeg, String audio) {
        int sr0 = 44100;
        try {
            /* 优先 ffprobe（如果有），没有就用 ffmpeg -i 解析采样率（ffmpeg 一定有，变调就靠它） */
            String fp = ffmpeg.replace("ffmpeg.exe", "ffprobe.exe");
            if (new File(fp).exists()) {
                Process pp = new ProcessBuilder(fp, "-v", "error", "-select_streams", "a:0",
                        "-show_entries", "stream=sample_rate", "-of", "default=noprint_wrappers=1:nokey=1",
                        audio).redirectErrorStream(true).start();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(pp.getInputStream()));
                String line = br.readLine();
                if (line != null) { try { sr0 = Integer.parseInt(line.trim()); return sr0; } catch (Exception ignored) {} }
                pp.waitFor();
            }
            /* ffprobe 缺失：ffmpeg -i 输出里有 "48000 Hz" 之类，正则抓第一个音频采样率 */
            Process p = new ProcessBuilder(ffmpeg, "-i", audio).redirectErrorStream(true).start();
            java.io.BufferedReader br2 = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String l;
            java.util.regex.Pattern pat = java.util.regex.Pattern.compile("(\\d{4,5})\\s*Hz");
            while ((l = br2.readLine()) != null) {
                java.util.regex.Matcher m = pat.matcher(l);
                if (m.find()) {
                    try { sr0 = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
                    break;
                }
            }
            p.waitFor();
        } catch (Exception ignored) {}
        return sr0;
    }

    /** 一键重唱：回到 00:00，评分清零重新来 */
    private void restartSong() {
        if (currentIndex < 0 || currentIndex >= songs.size()) return;
        if (!AudioEngine.AVAILABLE) return;
        if (AudioEngine.getState() != 0) AudioEngine.seek(0);
        else AudioEngine.play(songs.get(currentIndex).path);
        ktvScore = 0; ktvTotal = 0; ktvPitch = 0; ktvVol = -90; ktvLastPos = 0;
        ktvLineIdx = -1; ktvLineScore = 0; ktvLineTotal = 0; ktvLineScorePct = 0;
        ktvActive = true;
        Song s = songs.get(currentIndex);
        if (ktvTimer == null && s != null) {
            ktvTimer = new javax.swing.Timer(100, e -> ktvTick(s));
            ktvTimer.start();
        }
        if (ktvStatusL != null) ktvStatusL.setText("重唱啦！");
        if (ktvGradeL != null) ktvGradeL.setText(" ");
        if (ktvJump != null) ktvJump.setPitch(-1, -1, 0);
        statusLabel.setText("重唱：" + (s == null ? "" : s.display()));
    }

    /** 麦克风弹窗：返听开关 + 麦音量 + 混响（KTV 演唱设置） */
    private void showMicPopup(final RoundedButton invoker) {
        if (ktvEngine == null) return;
        final JPopupMenu pop = new JPopupMenu();
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        /* 返听开关 */
        final JToggleButton mon = new JToggleButton("返听", ktvEngine.monitorOn);
        mon.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        mon.setFocusPainted(false);
        mon.setPreferredSize(new Dimension(64, 52));
        mon.setBackground(ktvEngine.monitorOn ? new Color(0x5C, 0xE0, 0xB0) : Theme.col(0xE9EDF3, 0x2A3244));
        mon.addActionListener(e -> {
            ktvEngine.setMonitor(mon.isSelected());
            mon.setBackground(mon.isSelected() ? new Color(0x5C, 0xE0, 0xB0) : Theme.col(0xE9EDF3, 0x2A3244));
            if (ktvStatusL != null) ktvStatusL.setText(mon.isSelected() ? "返听已开（戴耳机，外放会啸叫）" : "返听已关");
        });
        /* 麦音量滑杆（提前声明：防啸叫按钮需要引用它做钳制） */
        final JSlider gain = new JSlider(javax.swing.SwingConstants.VERTICAL, 0, 200, (int) (ktvEngine.micGain * 100));
        gain.setOpaque(false); gain.setPreferredSize(new Dimension(36, 120));
        micGainSlider = gain;   /* 记录引用：啸叫检测自动压增益时同步滑杆 */
        gain.addChangeListener(e -> {
            if (micAntiHowl && gain.getValue() > 60) gain.setValue(60);   /* 防啸叫模式：麦增益钳制 60% */
            ktvEngine.setMicGain(gain.getValue() / 100.0);
        });
        /* 外放防啸叫模式：返听自动开 + 麦增益钳制 60%（连音箱唱歌用） */
        final JToggleButton anti = new JToggleButton("防啸叫", micAntiHowl);
        anti.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        anti.setFocusPainted(false);
        anti.setPreferredSize(new Dimension(64, 52));
        anti.setToolTipText("音箱外放唱歌：返听自动开启，麦音量钳制在 60%，避免嗷叫");
        anti.setBackground(micAntiHowl ? new Color(0x5C, 0xE0, 0xB0) : Theme.col(0xE9EDF3, 0x2A3244));
        anti.addActionListener(e -> {
            micAntiHowl = anti.isSelected();
            anti.setBackground(anti.isSelected() ? new Color(0x5C, 0xE0, 0xB0) : Theme.col(0xE9EDF3, 0x2A3244));
            if (micAntiHowl) {
                ktvEngine.setMonitor(true);                 /* 防啸叫模式强制开返听 */
                mon.setSelected(true);
                mon.setBackground(new Color(0x5C, 0xE0, 0xB0));
                if (gain.getValue() > 60) gain.setValue(60);  /* 钳制麦增益到安全值 */
                startAntiHowlTimer();
                if (ktvStatusL != null) ktvStatusL.setText("防啸叫已开：返听限 60%，麦克风请勿正对音箱");
            } else {
                stopAntiHowlTimer();
                if (ktvStatusL != null) ktvStatusL.setText("防啸叫已关（外放唱歌请压低麦音量）");
            }
        });
        /* 麦音量 */
        JPanel g1 = new JPanel(); g1.setOpaque(false); g1.setLayout(new BoxLayout(g1, BoxLayout.Y_AXIS));
        JLabel l1 = new JLabel("麦音量", SwingConstants.CENTER);
        l1.setFont(new Font("Microsoft YaHei", Font.BOLD, 11)); l1.setForeground(new Color(0x8A, 0x93, 0xA6));
        l1.setAlignmentX(Component.CENTER_ALIGNMENT);
        g1.add(l1); g1.add(Box.createVerticalStrut(4)); g1.add(gain);
        /* 混响 */
        JPanel g2 = new JPanel(); g2.setOpaque(false); g2.setLayout(new BoxLayout(g2, BoxLayout.Y_AXIS));
        JLabel l2 = new JLabel("混响", SwingConstants.CENTER);
        l2.setFont(new Font("Microsoft YaHei", Font.BOLD, 11)); l2.setForeground(new Color(0x8A, 0x93, 0xA6));
        l2.setAlignmentX(Component.CENTER_ALIGNMENT);
        final JSlider rev = new JSlider(javax.swing.SwingConstants.VERTICAL, 0, 100, (int) (ktvEngine.reverbMix * 100));
        rev.setOpaque(false); rev.setPreferredSize(new Dimension(36, 120));
        rev.addChangeListener(e -> ktvEngine.setReverb(rev.getValue() / 100.0));
        g2.add(l2); g2.add(Box.createVerticalStrut(4)); g2.add(rev);
        p.add(Box.createHorizontalStrut(10));
        p.add(mon);
        p.add(Box.createHorizontalStrut(10));
        p.add(anti);
        p.add(Box.createHorizontalStrut(14));
        p.add(g1);
        p.add(Box.createHorizontalStrut(10));
        p.add(g2);
        p.add(Box.createHorizontalStrut(10));
        pop.add(p);
        pop.show(invoker, 0, -pop.getPreferredSize().height - 8);
    }
    /* ---- 外放防啸叫：啸叫检测（频谱单一尖峰振荡特征）→ 自动压低返听增益 ---- */
    private void startAntiHowlTimer() {
        if (antiHowlTimer == null) {
            antiHowlTimer = new javax.swing.Timer(150, e -> checkAntiHowl());
        }
        antiHowlTimer.start();
    }

    private void stopAntiHowlTimer() {
        if (antiHowlTimer != null) antiHowlTimer.stop();
        howlFrames = 0;
    }

    private void checkAntiHowl() {
        if (!micAntiHowl || ktvEngine == null || !ktvEngine.monitorOn) return;
        if (!AudioEngine.AVAILABLE) return;
        float[] sp = AudioEngine.getSpectrum(64);
        if (sp == null || sp.length < 8) return;
        double total = 0, max = 0;
        for (int i = 0; i < sp.length; i++) {
            total += sp[i];
            if (sp[i] > max) max = sp[i];
        }
        if (total < 1e-5) { howlFrames = 0; return; }   /* 静音不计 */
        double ratio = max / total;                     /* 峰值频点占总能量比例：啸叫是窄带振荡，能量高度集中 */
        if (ratio > 0.55) {
            howlFrames++;
            if (howlFrames >= 3) {                      /* 连续 3 帧（约 450ms）→ 判定为啸叫 */
                howlFrames = 0;
                ktvEngine.setMicGain(Math.min(ktvEngine.micGain, 0.20));   /* 自动压到 20% */
                if (micGainSlider != null && micGainSlider.isShowing()) micGainSlider.setValue(20);
                if (ktvStatusL != null) ktvStatusL.setText("检测到啸叫：返听已自动压到 20%，麦克风请远离音箱");
            }
        } else {
            howlFrames = 0;
        }
    }

    private void refreshNpButtons() {
        if (npVocalBtn != null) npVocalBtn.setOn(vocalMode);
        if (npInstBtn != null) npInstBtn.setOn(instMode);
        if (npKaraBtn != null) npKaraBtn.setOn(npKaraOn);
        /* 播放中显示暂停图标，暂停/停止时显示播放图标 */
        if (npPlayBtn != null) {
            boolean playing = AudioEngine.AVAILABLE && AudioEngine.getState() == 1;
            npPlayBtn.setIconType(playing ? RoundIconButton.IconType.PAUSE : RoundIconButton.IconType.PLAY);
        }
    }

    /** 沉浸式页：滚动歌词（当前句居中平滑滚动 + 逐字高亮 + KTV 本句评分） */
    private void updateNpLyric(int idx) {
        if (!immersive || npKtvLrc == null) return;
        npKtvLrc.update(idx, -1, ktvLineScoreText(), ktvActive);
    }

    /** 沉浸式页：带逐字进度更新（播放进度驱动） */
    private void updateNpLrc(int idx, long pos, double chars) {
        if (!immersive || npKtvLrc == null) return;
        npKtvLrc.update(idx, chars, ktvLineScoreText(), ktvActive);
        if (idx != lastNpLrcLogIdx) {
            lastNpLrcLogIdx = idx;
            lrcLog("npKtvLrc idx=" + idx + " now='" + (idx >= 0 && idx < lrcModel.size() ? lrcModel.get(idx).text : "")
                    + "' w=" + npKtvLrc.getWidth() + " h=" + npKtvLrc.getHeight()
                    + " visible=" + npKtvLrc.isVisible() + " immersive=" + immersive + " size=" + lrcModel.size());
        }
    }

    /** KTV 逐句评分文本（唱到哪句给哪句的分，带评级字母） */
    private String ktvLineScoreText() {
        if (!ktvActive) return "";
        if (ktvLineTotal > 0) {
            double pct = Math.max(0, Math.min(100, ktvLineScore / ktvLineTotal * 100));
            return String.format("本句 %.0f%%（%s）", pct, KtvEngine.grade(pct));
        }
        if (ktvLineScorePct > 0) {
            double pct = Math.max(0, Math.min(100, ktvLineScorePct));
            return String.format("上一句 %.0f%%（%s）", pct, KtvEngine.grade(pct));
        }
        return "本句 ——";
    }


    /* 网络专辑图爬取（网易云公开接口）：异步搜索+下载，
     * 成功后回调更新封面显示；失败就静默，不打扰播放。
     * 下载结果缓存到 covers\<md5>.jpg（exe 所在目录），下次直接读本地。 */
    static class CoverFetcher {
        private static final File COVER_DIR = new File(MusicPlayerApp.USER_DIR + "\\covers");
        /** 网络封面下载上限：超大原图不下载，避免解码卡死 UI */
        private static final long MAX_COVER_BYTES = 8L * 1024 * 1024;
        private static final java.util.Set<String> FAILED =
                java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

        static void fetchAsync(Song s, Runnable onDone) {
            if (s == null || s.title == null || s.title.isEmpty()) return;
            final String key = s.title + "|" + s.artist;
            if (FAILED.contains(key)) return;                    /* 本次运行已失败过，不重试 */
            File cache = cacheFile(s);
            if (cache.exists()) return;                          /* 已爬过 */
            Thread t = new Thread(() -> {
                try {
                    COVER_DIR.mkdirs();   /* 目录不存在先创建，否则 createTempFile 抛异常导致爬取静默失败 */
                    File out = File.createTempFile("cover_", ".jpg", COVER_DIR);
                    ProcessBuilder pb = new ProcessBuilder(
                            PYTHON, BASE_DIR + "\\src\\python\\fetch_cover.py",
                            s.title, s.artist == null ? "" : s.artist, out.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    byte[] buf = new byte[4096];
                    java.io.InputStream is = p.getInputStream();
                    while (is.read(buf) >= 0) { /* 排空输出，防阻塞 */ }
                    int rc = p.waitFor();
                    if (rc == 0 && out.length() > 0 && out.length() <= MAX_COVER_BYTES) {
                        if (!cache.exists()) {
                            COVER_DIR.mkdirs();
                            java.nio.file.Files.move(out.toPath(), cache.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            out.delete();
                        }
                        javax.swing.SwingUtilities.invokeLater(onDone);
                    } else {
                        out.delete();
                        FAILED.add(key);
                    }
                } catch (Exception e) {
                    FAILED.add(key);
                }
            }, "cover-fetch");
            t.setDaemon(true);
            t.start();
        }

        static File cacheFile(Song s) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
                byte[] d = md.digest((s.title + "|" + s.artist).getBytes("UTF-8"));
                StringBuilder sb = new StringBuilder();
                for (byte b : d) sb.append(String.format("%02x", b));
                return new File(COVER_DIR, sb + ".jpg");
            } catch (Exception e) {
                return new File(COVER_DIR, "unknown.jpg");
            }
        }
    }

    /* 封面加载：优先找同目录的 cover/folder/album 图片，其次解析
     * MP3 ID3v2 内嵌 APIC、FLAC PICTURE 块。 */
    static class CoverLoader {
        /* 封面 LRU 缓存（上限 20 张）：频繁切歌不反复读文件解码 */
        private static final java.util.Map<String, Image> CACHE =
                new java.util.LinkedHashMap<String, Image>(32, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(java.util.Map.Entry<String, Image> e) {
                        return size() > 20;
                    }
                };

        static Image coverFor(Song s) {
            Image cached = CACHE.get(s.path);
            if (cached != null) return cached;
            Image img = loadCover(s);
            if (img != null) CACHE.put(s.path, img);
            return img;
        }

        private static Image loadCover(Song s) {
            /* 网络爬取缓存目录（歌曲名+歌手 MD5）：已爬过的直接读本地 */
            File covCache = CoverFetcher.cacheFile(s);
            if (covCache != null && covCache.exists()) {
                Image im = load(covCache);
                if (im != null) return im;
            }
            File f = new File(s.path);
            File dir = f.getParentFile();
            if (dir != null) {
                for (String n : new String[]{"cover.jpg", "cover.png", "folder.jpg", "folder.png", "album.jpg", "album.png"}) {
                    File c = new File(dir, n);
                    if (c.exists()) {
                        Image im = load(c);
                        if (im != null) return im;
                    }
                }
                File[] arts = dir.listFiles((d, name) ->
                        name.matches("(?i)AlbumArt_.*\\.(jpg|jpeg|png)") || name.matches("(?i)AlbumArtSmall\\.(jpg|jpeg|png)"));
                if (arts != null && arts.length > 0) {
                    Image im = load(arts[0]);
                    if (im != null) return im;
                }
            }
            if ("mp3".equalsIgnoreCase(s.format)) {
                Image im = id3Cover(f);
                if (im != null) return im;
            }
            if ("flac".equalsIgnoreCase(s.format)) {
                Image im = flacCover(f);
                if (im != null) return im;
            }
            return null;
        }

        /** 缓存封面最大边长：超出等比缩小，降低解码/内存占用 */
        private static final int MAX_COVER_DIM = 600;

        private static Image load(File f) {
            try {
                if (f.length() > 8L * 1024 * 1024) return null;   /* 超大图不加载，防卡 UI */
                BufferedImage bi = ImageIO.read(f);
                if (bi == null) return null;
                int w = bi.getWidth(), h = bi.getHeight();
                int maxDim = Math.max(w, h);
                if (maxDim > MAX_COVER_DIM) {
                    double sc = (double) MAX_COVER_DIM / maxDim;
                    int nw = Math.max(1, (int) Math.round(w * sc));
                    int nh = Math.max(1, (int) Math.round(h * sc));
                    BufferedImage scaled = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D g = scaled.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(bi, 0, 0, nw, nh, null);
                    g.dispose();
                    return scaled;
                }
                return bi;
            } catch (Exception e) { return null; }
        }

        private static Image id3Cover(File f) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                byte[] h = new byte[10];
                if (raf.read(h) < 10) return null;
                if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') return null;
                boolean v24 = (h[3] & 0xFF) == 4;
                long tagLen = syncsafe(h, 6);
                int readLen = (int) Math.min(tagLen, 6L * 1024 * 1024);
                byte[] tag = new byte[readLen];
                raf.readFully(tag);
                int p = 0;
                if ((h[5] & 0x40) != 0 && tag.length > 6) {          /* 跳过扩展头（少见） */
                    int ext = v24 ? (int) syncsafe(tag, 0) : be32(tag, 0);
                    p = v24 ? ext : 4 + ext;
                }
                while (p + 10 <= tag.length) {
                    if (tag[p] == 0) break;                            /* padding */
                    String id = new String(tag, p, 4, "ISO-8859-1");
                    if (id.indexOf('\u0000') >= 0) break;
                    int size = v24 ? (int) syncsafe(tag, p + 4) : be32(tag, p + 4);
                    if (size <= 0 || p + 10 + size > tag.length) break;
                    if ("APIC".equals(id)) {
                        int d = p + 10;
                        int enc = tag[d] & 0xFF;
                        d++;
                        while (d < tag.length && tag[d] != 0) d++;     /* mime 到 NUL */
                        d++;
                        if (d >= tag.length) break;
                        d++;                                            /* picture type */
                        if (enc == 1) {                                 /* UTF-16：双 0 分隔 */
                            while (d + 1 < tag.length && !(tag[d] == 0 && tag[d + 1] == 0)) d++;
                            d += 2;
                        } else {
                            while (d < tag.length && tag[d] != 0) d++;
                            d++;
                        }
                        if (d >= tag.length) break;
                        int len = p + 10 + size - d;
                        if (len <= 0 || len > 8 * 1024 * 1024) break;
                        byte[] pic = new byte[len];
                        System.arraycopy(tag, d, pic, 0, len);
                        try { return ImageIO.read(new ByteArrayInputStream(pic)); } catch (Exception ignored) { return null; }
                    }
                    p += 10 + size;
                }
            } catch (Exception ignored) {}
            return null;
        }

        private static Image flacCover(File f) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                byte[] h = new byte[4];
                if (raf.read(h) < 4) return null;
                if (h[0] != 'f' || h[1] != 'L' || h[2] != 'a' || h[3] != 'C') return null;
                boolean last = false;
                while (!last) {
                    byte[] mb = new byte[4];
                    if (raf.read(mb) < 4) break;
                    last = (mb[0] & 0x80) != 0;
                    int type = mb[0] & 0x7F;
                    int len = ((mb[1] & 0xFF) << 16) | ((mb[2] & 0xFF) << 8) | (mb[3] & 0xFF);
                    if (type == 6) {
                        byte[] data = new byte[len];
                        raf.readFully(data);
                        if (data.length < 32) return null;
                        int mimeLen = be32(data, 4);
                        int descLen = be32(data, 8 + mimeLen);
                        int picStart = 32 + mimeLen + descLen;
                        int picLen = be32(data, picStart - 4);
                        if (picLen <= 0 || picStart + picLen > data.length || picLen > 8 * 1024 * 1024) return null;
                        byte[] pic = new byte[picLen];
                        System.arraycopy(data, picStart, pic, 0, picLen);
                        try { return ImageIO.read(new ByteArrayInputStream(pic)); } catch (Exception ignored) { return null; }
                    } else {
                        raf.skipBytes(len);
                    }
                    if (raf.getFilePointer() > 8L * 1024 * 1024) break;
                }
            } catch (Exception ignored) {}
            return null;
        }

        private static long syncsafe(byte[] b, int o) {
            return ((b[o] & 0x7F) << 21) | ((b[o + 1] & 0x7F) << 14) | ((b[o + 2] & 0x7F) << 7) | (b[o + 3] & 0x7F);
        }

        private static int be32(byte[] b, int o) {
            return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
        }
    }

    /* ---------- 系统托盘 ---------- */
    private void setupTray() {
        if (!SystemTray.isSupported()) return;
        try {
            BufferedImage img = null;
            try {
                Image raw = null;
                try { raw = ImageIO.read(new File(BASE_DIR + "\\icon.png")); } catch (Exception ignored) {}
                if (raw == null) {   /* 4.0.1 修复：jpackage exe 包内 app 目录无 icon.png 独立文件 → 回退 jar 内置 /icon.png（与主窗口图标同款双通道） */
                    java.io.InputStream is = MusicPlayerApp.class.getResourceAsStream("/icon.png");
                    if (is != null) { try { raw = ImageIO.read(is); } catch (Exception ignored) {} }
                }
                if (raw != null) {
                    img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D gi = img.createGraphics();
                    gi.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    gi.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    gi.drawImage(raw, 0, 0, 32, 32, null);
                    gi.dispose();
                }
            } catch (Exception ignored) {}
            if (img == null) {
                img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = img.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setPaint(new GradientPaint(0, 0, C_ACCENT, 32, 32, C_ACCENT2));
                g.fillOval(2, 2, 28, 28);
                g.setColor(Color.WHITE);
                g.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 19));
                FontMetrics fm = g.getFontMetrics();
                String s = "♪";
                g.drawString(s, (32 - fm.stringWidth(s)) / 2, (32 - fm.getHeight()) / 2 + fm.getAscent());
                g.dispose();
            }

            trayIcon = new TrayIcon(img, "聆境");
            trayIcon.setImageAutoSize(true);
            /* AWT PopupMenu 在部分 Windows 系统上中文会渲染成方块（字体被系统忽略），
             * 改用 Swing JPopupMenu 自绘菜单，字体完全可控。 */
            trayIcon.addMouseListener(new MouseAdapter() {
                public void mousePressed(MouseEvent e) { if (e.isPopupTrigger()) showTrayPopup(); }
                public void mouseReleased(MouseEvent e) { if (e.isPopupTrigger()) showTrayPopup(); }
            });
            trayIcon.addActionListener(e -> toggleWindow());
            SystemTray.getSystemTray().add(trayIcon);
        } catch (Exception ignored) {}
    }

    private JWindow trayInvoker;   /* 承载 Swing 菜单的不可见窗口（托盘菜单定位用） */

    /** 托盘右键：Swing 自绘菜单（中文字体正常） */
    private void showTrayPopup() {
        try {
            if (trayInvoker == null) {
                trayInvoker = new JWindow();
                trayInvoker.setSize(0, 0);
                trayInvoker.setFocusableWindowState(false);
                trayInvoker.setAlwaysOnTop(true);
            }
            Point p = MouseInfo.getPointerInfo().getLocation();
            trayInvoker.setLocation(p.x, p.y);
            trayInvoker.setVisible(true);
            Font f = new Font("Microsoft YaHei", Font.PLAIN, 12);
            JPopupMenu m = new JPopupMenu();
            m.setFont(f);
            m.setBorder(BorderFactory.createLineBorder(Theme.col(0xE5E8EF, 0x333D49)));
            JMenuItem show = new JMenuItem("显示/隐藏窗口"); show.setFont(f);
            show.addActionListener(e -> toggleWindow());
            JMenuItem play = new JMenuItem("播放 / 暂停"); play.setFont(f);
            play.addActionListener(e -> togglePlayPause());
            JMenuItem prevItem = new JMenuItem("上一首"); prevItem.setFont(f);
            prevItem.addActionListener(e -> prev());
            JMenuItem nextItem = new JMenuItem("下一首"); nextItem.setFont(f);
            nextItem.addActionListener(e -> next());
            JMenuItem quit = new JMenuItem("退出播放器"); quit.setFont(f);
            quit.addActionListener(e -> exitApp());
            m.add(show);
            m.addSeparator();
            m.add(play);
            m.add(prevItem);
            m.add(nextItem);
            m.addSeparator();
            m.add(quit);
            m.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
                public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) { trayInvoker.setVisible(false); }
                public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) { trayInvoker.setVisible(false); }
                public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {}
            });
            m.show(trayInvoker, 0, 0);
            trayInvoker.toFront();
        } catch (Exception ignored) {}
    }

    private void toggleWindow() {
        frame.setVisible(!frame.isVisible());
        if (frame.isVisible()) {
            frame.setState(Frame.NORMAL);
            frame.toFront();
        }
    }

    /** 真正退出：先停音频、保存记忆，再结束进程（杜绝"关了还响"） */
    private void exitApp() {
        try { if (frame != null) frame.dispose(); } catch (Throwable ignored) {}
        Thread cleaner = new Thread(() -> {
            try { if (AudioEngine.AVAILABLE) AudioEngine.stop(); } catch (Throwable ignored) {}
            try { saveState(); } catch (Throwable ignored) {}
        }, "exit-cleaner");
        cleaner.setDaemon(true);
        cleaner.start();
        try { cleaner.join(1500); } catch (InterruptedException ignored) {}
        System.exit(0);
    }

    /** 更新模式按钮颜色：开启的按钮变蓝渐变 */
    private void updateModeButtonColor() {
        if (vocalBtn != null) vocalBtn.setOn(vocalMode);
        if (instBtn != null) instBtn.setOn(instMode);
        if (karaBtn != null) karaBtn.setOn(karaMode);
    }

    /* 后台清理缓存：① 超过 30 天的转码/封面缓存删除；② cache 总量超 3GB 时按最旧删到 2.4GB，
     * ③ vocals（分离/变调）限 2GB 删到 1.5GB；④ 变调缓存单独限 600MB。
     * 4.0.1：改为周期执行（启动 8 秒后首跑，之后每 10 分钟一轮）——变调/分离缓存运行中及时回收，不再攒到几 GB。 */
    private void startCacheCleaner() {
        new Thread(() -> {
            try {
                Thread.sleep(8000);   /* 启动 8 秒后再清理，不抢首屏 */
                while (true) {
                    long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
                    for (String dir : new String[]{CACHE_DIR, USER_DIR + "\\covers", VOCAL_DIR}) {
                        File d = new File(dir);
                        if (!d.isDirectory()) continue;
                        File[] fs = d.listFiles();
                        if (fs == null) continue;
                        for (File f : fs) {
                            if (f.isFile() && f.lastModified() < cutoff) f.delete();
                        }
                    }
                    /* ② 总量限制：cache 超 3GB 时按修改时间从旧到新删，直到 ≤ 2.4GB */
                    final long MAX_CACHE = 3L * 1024 * 1024 * 1024;    /* 3GB */
                    final long TARGET_CACHE = (long) (MAX_CACHE * 0.8); /* 清到 2.4GB */
                    File cd = new File(CACHE_DIR);
                    File[] cf = cd.isDirectory() ? cd.listFiles() : null;
                    if (cf != null && cf.length > 0) {
                        java.util.Arrays.sort(cf, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                        long total = 0;
                        for (File f : cf) if (f.isFile()) total += f.length();
                        if (total > MAX_CACHE) {
                            for (File f : cf) {
                                if (total <= TARGET_CACHE) break;
                                if (f.isFile() && f.delete()) total -= f.length();
                            }
                        }
                    }
                    /* ③ vocals 每个分离结果 20-60MB，单独限 2GB，按最旧删到 1.5GB */
                    File vd = new File(VOCAL_DIR);
                    File[] vf = vd.isDirectory() ? vd.listFiles() : null;
                    if (vf != null && vf.length > 0) {
                        java.util.Arrays.sort(vf, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                        long vtotal = 0;
                        for (File f : vf) if (f.isFile()) vtotal += f.length();
                        final long MAX_VOCAL = 2L * 1024 * 1024 * 1024;
                        final long TARGET_VOCAL = (long) (MAX_VOCAL * 0.75);
                        if (vtotal > MAX_VOCAL) {
                            for (File f : vf) {
                                if (vtotal <= TARGET_VOCAL) break;
                                if (f.isFile() && f.delete()) vtotal -= f.length();
                            }
                        }
                    }
                    /* ④ 变调缓存（kara_norm_v2_*）单独限 600MB，删到 400MB —— 变调是临时产物，不攒大 */
                    if (vd.isDirectory()) {
                        File[] kf = vd.listFiles((d, n) -> n.startsWith("kara_norm_v2_"));
                        if (kf != null && kf.length > 0) {
                            java.util.Arrays.sort(kf, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                            long ktotal = 0;
                            for (File f : kf) if (f.isFile()) ktotal += f.length();
                            final long MAX_KARA = 600L * 1024 * 1024;
                            final long TARGET_KARA = 400L * 1024 * 1024;
                            if (ktotal > MAX_KARA) {
                                for (File f : kf) {
                                    if (ktotal <= TARGET_KARA) break;
                                    if (f.isFile() && f.delete()) ktotal -= f.length();
                                }
                            }
                        }
                    }
                    Thread.sleep(600000);   /* 每 10 分钟一轮 */
                }
            } catch (Exception ignored) {}
        }, "cache-cleaner").start();
    }

    /* --- 底部：控制区（对齐 MORIN：左歌曲信息 + 中进度 + 右控制/音量） --- */
    private JPanel buildBottom() {
        JPanel bottom = new JPanel(new BorderLayout(16, 0));
        bottom.setBackground(C_PANEL);
        bottom.setBorder(new TopLineBorder(12, 18, 12, 18));

        /* 左：封面缩略 + 歌名/歌手（正方形封面，专辑图完整显示不变形） */
        bottomCover = new CoverPanel();
        bottomCover.setPreferredSize(new Dimension(72, 72));
        bottomCover.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        bottomCover.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) { toggleImmersive(); }
        });
        JPanel infoBox = new JPanel(new BorderLayout(10, 0));
        infoBox.setBackground(C_PANEL);
        infoBox.add(bottomCover, BorderLayout.WEST);
        JPanel infoText = new JPanel();
        infoText.setLayout(new BoxLayout(infoText, BoxLayout.Y_AXIS));
        infoText.setBackground(C_PANEL);
        infoText.setBorder(new EmptyBorder(2, 0, 0, 0));
        bottomTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 14));
        bottomTitle.setForeground(C_TEXT);
        bottomTitle.setBorder(new EmptyBorder(0, 0, 3, 0));
        bottomArtist.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        bottomArtist.setForeground(C_SUB);
        infoText.add(bottomTitle);
        infoText.add(bottomArtist);
        infoBox.add(infoText, BorderLayout.CENTER);
        bottom.add(infoBox, BorderLayout.WEST);

        /* 中：进度条 + 律动合一（一条彩虹波形，进度线叠在律动上方，一体感） */
        midBox = new ProgressWavePanel();
        midBox.setBackground(C_PANEL);
        bottom.add(midBox, BorderLayout.CENTER);

        /* 右：控制按钮 + 音量 */
        JPanel rightBox = new JPanel(new BorderLayout(18, 0));
        rightBox.setBackground(C_PANEL);

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 2));
        btnRow.setBackground(C_PANEL);
        JButton btnPrev = new RoundIconButton(RoundIconButton.IconType.PREV, "上一首");
        btnPrev.addActionListener(e -> prev());
        final RoundIconButton btnToggle = new RoundIconButton(RoundIconButton.IconType.PLAY, "播放/暂停");
        btnToggle.setPreferredSize(new Dimension(52, 52));
        btnToggle.addActionListener(e -> togglePlayPause());
        JButton btnStop = new RoundIconButton(RoundIconButton.IconType.STOP, "停止");
        btnStop.addActionListener(e -> {
            manualStop = true;
            if (AudioEngine.AVAILABLE) AudioEngine.stop();
            setPlayIcons(RoundIconButton.IconType.PLAY);
        });
        JButton btnNext = new RoundIconButton(RoundIconButton.IconType.NEXT, "下一首");
        btnNext.addActionListener(e -> next());
        /* X5（v3.8）：定时睡眠 + 环境音入口（文字小按钮，弹出菜单选择） */
        sleepBtn = new FlatTextButton("定时", C_SUB);
        sleepBtn.setToolTipText("定时停止：播完当前曲 / 10-60 分钟后自动停止播放");
        sleepBtn.addActionListener(e -> showSleepMenu());
        ambienceBtn = new FlatTextButton("环境音", C_SUB);
        ambienceBtn.setToolTipText("白噪音 / 雨声 / 篝火 环境音，可与音乐同时播放（纯内置合成）");
        ambienceBtn.addActionListener(e -> showAmbienceMenu());
        btnRow.add(btnPrev); btnRow.add(btnToggle);
        btnRow.add(btnStop); btnRow.add(btnNext);
        btnRow.add(sleepBtn); btnRow.add(ambienceBtn);
        rightBox.add(btnRow, BorderLayout.CENTER);
        /* 播放键引用（随播放状态切换图标） */
        btnPlayRef = btnToggle;

        /* 音量行 */
        JPanel volRow = new JPanel(new BorderLayout(6, 0));
        volRow.setBackground(C_PANEL);
        JLabel volIcon = new JLabel("音量");
        volIcon.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        volIcon.setForeground(C_SUB);
        volRow.add(volIcon, BorderLayout.WEST);
        final JLabel volValue = new JLabel(volumeSlider.getValue() + "%");
        volValue.setForeground(C_SUB);
        volValue.setFont(new Font("Consolas", Font.PLAIN, 11));
        volumeSlider.setOpaque(false);
        volumeSlider.setUI(new ModernSliderUI(volumeSlider, true));
        volumeSlider.setPreferredSize(new Dimension(110, 20));
        volumeSlider.addChangeListener(e -> {
            volValue.setText(volumeSlider.getValue() + "%");
            if (AudioEngine.AVAILABLE) {
                applyVolume();
                AudioEngine.setBalance(balanceSlider.getValue());
            }
        });
        volRow.add(volumeSlider, BorderLayout.CENTER);
        volRow.add(volValue, BorderLayout.EAST);
        /* 响度统一开关：歌曲音量自动拉齐（EBU R128 目标 -14 LUFS） */
        loudBtn = new FlatTextButton("响度 自动", C_ACCENT);
        loudBtn.setToolTipText("响度统一：不同歌曲音量忽大忽小时自动拉齐。左键开/关");
        loudBtn.addActionListener(e -> toggleLoudness());
        JPanel volBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        volBtns.setBackground(C_PANEL);
        volBtns.add(loudBtn);
        /* 4.3：淡入淡出 + 自动串烧开关 */
        fadeBtn = new FlatTextButton("淡入淡出 开", C_ACCENT);
        fadeBtn.setToolTipText("淡入淡出：每首歌开头 1.5 秒淡入、播完前 3 秒淡出，切歌不炸耳。左键开/关");
        fadeBtn.addActionListener(e -> toggleFade());
        volBtns.add(fadeBtn);
        djBtn = new FlatTextButton("串烧 关", C_SUB);
        djBtn.setToolTipText("自动串烧：一首放完不按顺序，自动挑 BPM 最接近的歌接上（需已分析 BPM）。左键开/关");
        djBtn.addActionListener(e -> toggleDjMix());
        volBtns.add(djBtn);
        volRow.add(volBtns, BorderLayout.SOUTH);
        JPanel volWrap = new JPanel(new BorderLayout(0, 3));
        volWrap.setBackground(C_PANEL);
        volWrap.add(volRow, BorderLayout.CENTER);
        JLabel balMini = new JLabel(balanceSlider.getValue() == 0 ? "平衡 中"
                : (balanceSlider.getValue() < 0 ? "左 " + (-balanceSlider.getValue()) + "%" : "右 " + balanceSlider.getValue() + "%"));
        balMini.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        balMini.setForeground(C_SUB);
        balMini.setHorizontalAlignment(SwingConstants.CENTER);
        balanceSlider.setOpaque(false);
        balanceSlider.setUI(new ModernSliderUI(balanceSlider, true));
        balanceSlider.setPreferredSize(new Dimension(110, 14));
        balanceSlider.addChangeListener(e -> {
            int v = balanceSlider.getValue();
            balMini.setText(v == 0 ? "平衡 中" : (v < 0 ? "左 " + (-v) + "%" : "右 " + v + "%"));
            if (!balanceSlider.getValueIsAdjusting() && AudioEngine.AVAILABLE) {
                AudioEngine.setBalance(v);
            }
        });
        volWrap.add(balMini, BorderLayout.NORTH);
        JPanel balRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 0));
        balRow.setBackground(C_PANEL);
        balRow.add(balanceSlider);
        volWrap.add(balRow, BorderLayout.SOUTH);
        rightBox.add(volWrap, BorderLayout.EAST);

        bottom.add(rightBox, BorderLayout.EAST);

        /* 状态栏（居中细字） */
        statusLabel.setForeground(C_SUB);
        statusLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        statusLabel.setHorizontalAlignment(SwingConstants.CENTER);
        statusLabel.setBorder(new EmptyBorder(4, 0, 0, 0));
        JPanel wrap = new JPanel(new BorderLayout(0, 2));
        wrap.setBackground(C_PANEL);
        wrap.add(bottom, BorderLayout.CENTER);
        wrap.add(statusLabel, BorderLayout.SOUTH);
        return wrap;
    }

    /* ==================== X5 定时睡眠 + 环境音（v3.8） ==================== */

    /** 「定时」菜单：播完当前曲 / 10-60 分钟后停止 / 关闭 */
    private void showSleepMenu() {
        JPopupMenu m = new JPopupMenu();
        JMenuItem iEnd = new JMenuItem((sleepMode == 1 ? "✓ " : "") + "播完当前曲停止");
        iEnd.addActionListener(e -> {
            sleepMode = 1;
            sleepUntil = -1;
            if (sleepBtn != null) sleepBtn.setText("定时·尾曲");
            statusLabel.setText("定时：播完当前曲后停止");
            ensureSleepUi();
        });
        m.add(iEnd);
        for (int mi : new int[]{10, 20, 30, 60}) {
            final int mm = mi;
            JMenuItem it = new JMenuItem(mi + " 分钟后停止");
            it.addActionListener(e -> {
                sleepMode = 2;
                sleepUntil = System.currentTimeMillis() + mm * 60000L;
                if (sleepBtn != null) sleepBtn.setText("定时 " + mm + ":00");
                statusLabel.setText("定时：" + mm + " 分钟后停止");
                ensureSleepUi();
            });
            m.add(it);
        }
        m.addSeparator();
        JMenuItem iOff = new JMenuItem("关闭定时");
        iOff.addActionListener(e -> {
            sleepMode = 0;
            sleepUntil = -1;
            if (sleepBtn != null) sleepBtn.setText("定时");
            if (sleepUiTimer != null) sleepUiTimer.stop();
            statusLabel.setText("定时已关闭");
        });
        m.add(iOff);
        m.show(sleepBtn, 0, sleepBtn.getHeight());
    }

    /** 倒计时显示刷新（秒级）：到点由 tick 执行停止，这里只负责按钮文字 */
    private void ensureSleepUi() {
        if (sleepUiTimer == null) {
            sleepUiTimer = new javax.swing.Timer(1000, e -> {
                if (sleepMode == 2 && sleepUntil > 0) {
                    long left = sleepUntil - System.currentTimeMillis();
                    if (left <= 0) { doSleepStop(); }
                    else if (sleepBtn != null) sleepBtn.setText("定时 " + fmtSleep(left));
                } else if (sleepMode == 1) {
                    if (sleepBtn != null) sleepBtn.setText("定时·尾曲");
                } else {
                    if (sleepBtn != null) sleepBtn.setText("定时");
                    sleepUiTimer.stop();
                }
            });
        }
        sleepUiTimer.start();
    }

    private static String fmtSleep(long ms) {
        long s = Math.max(0, ms / 1000);
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    /** 定时触发：停音乐、停环境音、清定时（睡眠场景一起静音） */
    private void doSleepStop() {
        sleepMode = 0;
        sleepUntil = -1;
        if (sleepBtn != null) sleepBtn.setText("定时");
        if (sleepUiTimer != null) sleepUiTimer.stop();
        ambience.stop();
        if (ambienceBtn != null) ambienceBtn.setText("环境音");
        manualStop = true;
        if (AudioEngine.AVAILABLE) { try { AudioEngine.stop(); } catch (Throwable ignored) {} }
        setPlayIcons(RoundIconButton.IconType.PLAY);
        progressValue = 0;
        if (midBox != null) midBox.repaint();
        statusLabel.setText("定时已到，播放与环境音已停止");
    }

    /** 「环境音」菜单：白噪音 / 雨声 / 篝火 / 音量 / 关闭 */
    private void showAmbienceMenu() {
        JPopupMenu m = new JPopupMenu();
        for (int i = 1; i <= 3; i++) {
            final int t = i;
            JMenuItem it = new JMenuItem((ambience.type() == t ? "✓ " : "") + AmbienceEngine.NAMES[t]);
            it.addActionListener(e -> {
                boolean ok = ambience.start(t, ambienceVolume);
                if (ambienceBtn != null) ambienceBtn.setText(ambience.isOn() ? "环境音·" + AmbienceEngine.NAMES[t] : "环境音");
                statusLabel.setText(ok ? "环境音：" + AmbienceEngine.NAMES[t] + "（音量 " + ambienceVolume + "%）"
                        : "环境音启动失败：声卡被占用或不可用");
            });
            m.add(it);
        }
        m.addSeparator();
        JPanel volBox = new JPanel(new BorderLayout(6, 0));
        volBox.setBorder(new EmptyBorder(4, 8, 4, 8));
        volBox.setOpaque(false);
        JLabel vLab = new JLabel("音量 " + ambienceVolume + "%");
        vLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        JSlider vs = new JSlider(10, 100, ambienceVolume);
        vs.setPreferredSize(new Dimension(140, 20));
        vs.addChangeListener(e -> {
            ambienceVolume = vs.getValue();
            vLab.setText("音量 " + ambienceVolume + "%");
            ambience.setVolumePercent(ambienceVolume);
        });
        volBox.add(vLab, BorderLayout.WEST);
        volBox.add(vs, BorderLayout.CENTER);
        m.add(volBox);
        m.addSeparator();
        JMenuItem iOff = new JMenuItem("关闭环境音");
        iOff.addActionListener(e -> {
            ambience.stop();
            if (ambienceBtn != null) ambienceBtn.setText("环境音");
            statusLabel.setText("环境音已关闭");
        });
        m.add(iOff);
        m.show(ambienceBtn, 0, ambienceBtn.getHeight());
    }

    private void setScrollBarStyle(JScrollPane sp) {
        sp.getVerticalScrollBar().setUI(new DarkScrollBarUI());
        sp.getHorizontalScrollBar().setUI(new DarkScrollBarUI());
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(10, 0));
        attachFastWheel(sp);
    }

    /** 滚轮加速：默认一格只滚一行太慢，这里接管垂直滚轮，每格滚可视区高度约 1/3 */
    private void attachFastWheel(JScrollPane sp) {
        sp.addMouseWheelListener(e -> {
            JScrollBar bar = sp.getVerticalScrollBar();
            if (bar == null || !bar.isVisible()) return;
            int block = sp.getViewport().getHeight();
            int inc = Math.max(24, block / 3);
            int next = bar.getValue() + e.getWheelRotation() * inc;
            bar.setValue(next);
            e.consume();
        });
    }

    /* ================= 快捷键 ================= */

    private void bindHotkeys() {
        JComponent root = frame.getRootPane();
        InputMap im = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        ActionMap am = root.getActionMap();
        bind(im, am, "SPACE", "playToggle", e -> togglePlayPause());
        bind(im, am, "LEFT", "seekBack", e -> nudgeSeek(-5000));
        bind(im, am, "RIGHT", "seekFwd", e -> nudgeSeek(5000));
        bind(im, am, "UP", "volUp", e -> nudgeVolume(5));
        bind(im, am, "DOWN", "volDown", e -> nudgeVolume(-5));
        bind(im, am, "control O", "openFolder", e -> chooseFolder());
        bind(im, am, "ENTER", "playSelected", e -> playSelected());
        bind(im, am, "M", "cycleMode", e -> cycleMode());
        bind(im, am, "F5", "prevTrack", e -> prev());                 /* 笔记本 Fn+F5 上一曲 */
        bind(im, am, "F6", "fnPlayToggle", e -> togglePlayPause());  /* 笔记本 Fn+F6 播放/暂停 */
        bind(im, am, "F7", "nextTrack", e -> next());                 /* 笔记本 Fn+F7 下一曲 */
        statusLabel.setText("快捷键：空格=播放/暂停 · ←→=快退快进 · ↑↓=音量 · Ctrl+O=选文件夹 · M=模式 · Enter=播放选中 · Fn+F5/F6/F7=上一曲/播放暂停/下一曲");
    }

    private void bind(InputMap im, ActionMap am, String key, String name, ActionListener a) {
        im.put(KeyStroke.getKeyStroke(key), name);
        am.put(name, new AbstractAction() {
            public void actionPerformed(ActionEvent e) { a.actionPerformed(e); }
        });
    }

    /** 播放表格当前选中行（过滤后也能正确对齐到 songs 索引） */
    private void playSelected() {
        int row = songTable.getSelectedRow();
        if (row >= 0) {
            int modelRow = songTable.convertRowIndexToModel(row);   /* 4.1.4：排序后 view→model */
            Song s = songTableModel.songAt(modelRow);
            int i = songs.indexOf(s);
            if (i >= 0) { playAt(i); return; }
        }
        if (currentIndex >= 0) playAt(currentIndex);
    }

    private void togglePlayPause() {
        if (!AudioEngine.AVAILABLE) return;
        int st = AudioEngine.getState();
        if (st == 1) {
            AudioEngine.pause();
            setPlayIcons(RoundIconButton.IconType.PLAY);
        } else if (st == 2) {
            AudioEngine.resume();
            setPlayIcons(RoundIconButton.IconType.PAUSE);
        } else {
            playSelected();
        }
    }

    /** 同步播放/暂停图标 */
    private void setPlayIcons(RoundIconButton.IconType t) {
        if (btnPlayRef != null) ((RoundIconButton) btnPlayRef).setIconType(t);
        refreshMiniPlayer();   /* 迷你悬浮窗同步播放/暂停 */
    }

    /* ==================== 迷你悬浮窗（置顶小窗） ==================== */
    private void buildMiniPlayer() {
        /* 独立 JFrame（无边框+置顶）：JWindow 认主窗口当 owner，主窗口最小化会连坐，
         * 改 JFrame 后完全独立，最小化/切换都不影响悬浮窗。 */
        miniWin = new javax.swing.JFrame();
        miniWin.setUndecorated(true);
        miniWin.setAlwaysOnTop(true);
        miniWin.setDefaultCloseOperation(javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE);
        /* 工具窗口类型：不在任务栏/Alt-Tab 单独立项（跟主窗口共用一个任务栏项），
         * 而且没有 owner，不受主窗口最小化影响。 */
        miniWin.setType(java.awt.Window.Type.UTILITY);
        miniWin.setBackground(new Color(0, 0, 0, 0));   /* 透明底：圆角外不显示黑块 */
        JPanel root = new JPanel(new BorderLayout(0, 4)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                /* 深色主题（与软件风格统一） */
                g2.setColor(Theme.col(0xF5F6F8, 0x1E242E));
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
                g2.setColor(Theme.col(0xC6CBD4, 0x34343A));
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
                g2.dispose();
            }
        };
        root.setOpaque(false);
        root.setBorder(new EmptyBorder(8, 10, 8, 10));
        /* 上排：封面 + 文字 + 控制按钮（含最小化） */
        JPanel topRow = new JPanel(new BorderLayout(8, 0));
        topRow.setOpaque(false);
        miniCoverL = new CoverPanel();
        miniCoverL.setPreferredSize(new Dimension(46, 46));
        topRow.add(miniCoverL, BorderLayout.WEST);
        JPanel text = new JPanel(new GridLayout(2, 1, 0, 2));
        text.setOpaque(false);
        miniTitle = new JLabel("未播放", SwingConstants.LEFT);
        miniTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        miniTitle.setForeground(Theme.col(0x2B3542, 0xF5F5F7));
        miniArtist = new JLabel("聆境", SwingConstants.LEFT);
        miniArtist.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        miniArtist.setForeground(Theme.col(0x8A93A6, 0x96989E));
        text.add(miniTitle);
        text.add(miniArtist);
        topRow.add(text, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 8));
        btns.setOpaque(false);
        RoundIconButton pv = new RoundIconButton(RoundIconButton.IconType.PREV, "上一首");
        pv.setPreferredSize(new Dimension(26, 26));
        pv.addActionListener(e -> prev());
        miniPlayBtn = new RoundIconButton(RoundIconButton.IconType.PAUSE, "播放/暂停");
        miniPlayBtn.setPreferredSize(new Dimension(26, 26));
        miniPlayBtn.addActionListener(e -> togglePlayPause());
        RoundIconButton nx = new RoundIconButton(RoundIconButton.IconType.NEXT, "下一首");
        nx.setPreferredSize(new Dimension(26, 26));
        nx.addActionListener(e -> next());
        JButton miniMinBtn = new JButton("—");
        miniMinBtn.setToolTipText("最小化迷你播放器（点主界面「迷你」可重新打开）");
        miniMinBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        miniMinBtn.setForeground(Theme.col(0x2B3542, 0xC9CDD4));
        miniMinBtn.setBackground(Theme.col(0xEDF0F4, 0x2A323E));
        miniMinBtn.setBorder(BorderFactory.createLineBorder(Theme.col(0xC6CBD4, 0x34343A)));
        miniMinBtn.setPreferredSize(new Dimension(22, 20));
        miniMinBtn.setFocusable(false);
        miniMinBtn.addActionListener(e -> {
            miniVisible = false;
            miniWin.setVisible(false);
            if (miniBtn != null) miniBtn.setText("迷你");
            saveMiniPlayerState();
        });
        btns.add(miniMinBtn);
        btns.add(pv);
        btns.add(miniPlayBtn);
        btns.add(nx);
        topRow.add(btns, BorderLayout.EAST);
        root.add(topRow, BorderLayout.NORTH);
        /* 下排：可点击跳转的进度条 */
        miniBar = new MiniProgressBar();
        miniBar.setPreferredSize(new Dimension(100, 14));
        root.add(miniBar, BorderLayout.SOUTH);
        miniWin.setContentPane(root);
        /* 默认尺寸 + 恢复上次窗口状态（屏幕外自动修正） */
        java.awt.Rectangle saved = loadMiniPlayerState();
        if (saved != null) {
            java.awt.Rectangle sb = frame.getGraphicsConfiguration().getBounds();
            int w = Math.max(260, Math.min(saved.width, 520));
            int h = Math.max(78, Math.min(saved.height, 200));
            int x = Math.max(sb.x, Math.min(saved.x, sb.x + sb.width - w));
            int y = Math.max(sb.y, Math.min(saved.y, sb.y + sb.height - h));
            miniWin.setBounds(x, y, w, h);
        } else {
            miniWin.setSize(320, 84);
            miniWin.setLocationRelativeTo(frame);
        }
        /* 拖动 / 缩放 悬浮窗 */
        final Point[] drag = {null};
        final boolean[] resizing = {false};
        final int EDGE = 14;
        root.addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                if (e.getComponent() == miniBar) return;   /* 进度条区域：窗口不响应拖动 */
                int w = root.getWidth(), h = root.getHeight();
                if (e.getX() >= w - EDGE && e.getY() >= h - EDGE) resizing[0] = true;
                else { resizing[0] = false; drag[0] = e.getPoint(); }
            }
            public void mouseReleased(MouseEvent e) {
                drag[0] = null;
                if (resizing[0]) { resizing[0] = false; saveMiniPlayerState(); }
            }
        });
        root.addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseDragged(MouseEvent e) {
                if (e.getComponent() == miniBar) return;   /* 进度条拖动不带动窗口 */
                if (resizing[0]) {
                    Point p = miniWin.getLocation();
                    int w = Math.max(260, e.getX() + 20);
                    int h = Math.max(78, e.getY() + 40);
                    miniWin.setSize(w, h);
                } else if (drag[0] != null) {
                    Point p = miniWin.getLocation();
                    miniWin.setLocation(p.x + e.getX() - drag[0].x, p.y + e.getY() - drag[0].y);
                }
            }
            public void mouseMoved(MouseEvent e) {
                int w = root.getWidth(), h = root.getHeight();
                root.setCursor(Cursor.getPredefinedCursor(
                        (e.getX() >= w - EDGE && e.getY() >= h - EDGE) ? Cursor.SE_RESIZE_CURSOR : Cursor.DEFAULT_CURSOR));
            }
        });
        miniWin.addComponentListener(new java.awt.event.ComponentAdapter() {
            public void componentMoved(java.awt.event.ComponentEvent e) { saveMiniPlayerState(); }
            public void componentResized(java.awt.event.ComponentEvent e) { saveMiniPlayerState(); }
        });
    }

    private void toggleMiniPlayer() {
        if (miniWin == null) buildMiniPlayer();
        miniVisible = !miniVisible;
        if (miniVisible) {
            if (frame.isAlwaysOnTop()) {   /* 互斥：关掉主窗口置顶，迷你窗独占置顶 */
                frame.setAlwaysOnTop(false);
                if (pinBtn != null) { pinBtn.setText("置顶"); pinBtn.setForeground(C_TEXT); }
            }
            miniWin.setVisible(true);      /* 先显示再刷新（refresh 有 isVisible 守卫，顺序颠倒会跳过首次刷新） */
            refreshMiniPlayer();
            miniWin.setAlwaysOnTop(true);   /* 显示后再设一次，Windows 上更稳 */
            miniWin.toFront();
            if (miniBtn != null) { miniBtn.setText("迷你 开"); miniBtn.setForeground(C_ACCENT); }
        } else {
            miniWin.setVisible(false);
            if (miniBtn != null) { miniBtn.setText("迷你"); miniBtn.setForeground(C_TEXT); }
        }
    }

    /** 迷你悬浮窗同步：歌名/歌手/封面/播放状态 */
    private void refreshMiniPlayer() {
        if (miniWin == null) return;
        Song s = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        if (s != null) {
            miniTitle.setText(s.title.isEmpty() ? s.path : s.title);
            miniArtist.setText(s.artist.isEmpty() ? "聆境" : s.artist);
            java.awt.Image img = CoverLoader.coverFor(s);
            miniCoverL.setCover(img);
        } else {
            miniTitle.setText("未播放");
            miniArtist.setText("聆境");
            miniCoverL.setCover(null);
        }
        int st = AudioEngine.AVAILABLE ? AudioEngine.getState() : 0;
        if (miniPlayBtn != null) miniPlayBtn.setIconType(st == 1 ? RoundIconButton.IconType.PAUSE : RoundIconButton.IconType.PLAY);
        miniLastSt = st;
        /* X1：切歌/打开时立即同步进度条 */
        if (miniBar != null) miniBar.setProgress(AudioEngine.AVAILABLE ? AudioEngine.getPosition() : 0,
                AudioEngine.AVAILABLE ? AudioEngine.getDuration() : 0);
    }

    private void nudgeSeek(long deltaMs) {
        if (!AudioEngine.AVAILABLE || AudioEngine.getState() == 0) return;
        long pos = AudioEngine.getPosition();
        long dur = AudioEngine.getDuration();
        long target = Math.max(0, Math.min(dur > 0 ? dur : Long.MAX_VALUE, pos + deltaMs));
        AudioEngine.seek(target);
        if (midBox != null) midBox.repaint();
    }

    private void nudgeVolume(int delta) {
        int v = Math.max(0, Math.min(100, volumeSlider.getValue() + delta));
        volumeSlider.setValue(v);
        if (AudioEngine.AVAILABLE) AudioEngine.setVolume(v);
    }

    /* ================= 拖拽播放 ================= */

    private void setupFileDrop() {
        frame.setTransferHandler(new TransferHandler() {
            @Override
            public boolean canImport(TransferSupport support) {
                return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }
            @Override
            public boolean importData(TransferSupport support) {
                try {
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) support.getTransferable()
                            .getTransferData(DataFlavor.javaFileListFlavor);
                    if (files == null || files.isEmpty()) return false;
                    File first = files.get(0);
                    if (first.isDirectory()) {
                        scanDir(first.getAbsolutePath());
                    } else {
                        playDroppedFiles(files);
                    }
                    return true;
                } catch (Exception e) {
                    statusLabel.setText("拖放失败：" + e.getMessage());
                    return false;
                }
            }
        });
    }

    private void playDroppedFiles(List<File> files) {
        List<Song> added = new ArrayList<>();
        Set<String> existing = new HashSet<>();
        for (Song x : songs) existing.add(x.path.toLowerCase());
        for (File f : files) {
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            if (dot < 0) continue;
            String ext = name.substring(dot + 1).toLowerCase();
            if (!isAudioExt(ext)) continue;
            if (!existing.add(f.getAbsolutePath().toLowerCase())) continue;   /* 已在列表，跳过 */
            Song s = new Song();
            s.path = f.getAbsolutePath();
            s.title = TextSanitizer.cleanName(name.substring(0, dot));   /* 拖入的文件名也先洗一遍（下载站的 u0026 之类） */
            s.artist = "";
            s.format = ext;
            s.duration = 0;
            songs.add(s);
            listModel.addElement(s);
            added.add(s);
        }
        if (!added.isEmpty()) {
            applyFilter();
            statusLabel.setText("已拖入 " + added.size() + " 首，开始播放");
            playAt(songs.size() - added.size());
        } else {
            statusLabel.setText("未识别到音频文件（支持 mp3/flac/wav/ogg/m4a/aac/wma）");
        }
    }

    private static boolean isAudioExt(String ext) {
        return ext.equals("mp3") || ext.equals("flac") || ext.equals("wav")
                || ext.equals("ogg") || ext.equals("m4a") || ext.equals("aac")
                || ext.equals("wma");
    }

    /* ================= 逻辑（保持不变） ================= */

    private void tick() {
        if (!AudioEngine.AVAILABLE) return;
        /* X5：定时到点（sleepMode=2）→ 停止播放与环境音 */
        if (sleepMode == 2 && sleepUntil > 0 && System.currentTimeMillis() >= sleepUntil) {
            doSleepStop();
            return;
        }
        int st = AudioEngine.getState();
        if (st != lastTickSt) {
            lrcLog("tick st " + lastTickSt + " -> " + st + ", pos=" + (AudioEngine.AVAILABLE ? AudioEngine.getPosition() : -1));
            lastTickSt = st;
        }
        if (st == 1) {
            modeSwitching = false; /* 开始播放了，切换完成，清标志 */
            long pos = AudioEngine.getPosition();
            /* 导唱混音：seek 到达目标位置才算切换完成，期间 st=0 不触发切歌 */
            if (guideSwitching && pos >= guideTargetPos - 800) {
                guideSwitching = false;
                debugLog("  [guide] 导唱混音切换完成 pos=" + pos);
            }
            long dur = AudioEngine.getDuration();
            updateFade(pos, dur);
            if (!draggingProgress && dur > 0) {
                progressValue = (int) (pos * 1000L / dur);
            }
            syncLyrics((long) (pos * activeSpeedRate));   /* 4.4：倍速播放时把播放时间换算回原曲时间轴对歌词 */
            long s = System.currentTimeMillis() / 1000;
            if (s - lastSaveTick >= 30) {   /* 30秒自动存一次，减少磁盘写入防卡顿 */
                lastSaveTick = s;
                saveState();
            }
        } else if (st == 0) {
            progressValue = 0;
            if (btnPlayRef != null) ((RoundIconButton) btnPlayRef).setIconType(RoundIconButton.IconType.PLAY);   /* setIconType 已做防闪烁处理 */
            /* 切换标志卡住太久（8s）强制解除：否则评分兜底/切歌会被永久卡死 */
            if (modeSwitching || guideSwitching) {
                long start = guideSwitching ? guideSwitchStart : modeSwitchStart;
                if (System.currentTimeMillis() - start > 8000) {
                    debugLog("  [tick] 切换标志卡死(8s)强制解除");
                    modeSwitching = false;
                    guideSwitching = false;
                }
            }
            /* 播完兜底出总分：KTV 评分中且真的播到尾 → 大分必出。
             * st=0 的原因很多（弹窗、调音量、切文件瞬间），只有位置确实到尾部才算唱完。 */
            if (ktvActive && ktvTotal > 0 && !modeSwitching && !guideSwitching) {
                long dur = AudioEngine.getDuration();
                boolean reallyEnded = dur > 0 && ktvLastPos >= dur - 2000;   /* 距结尾 2s 内 */
                if (reallyEnded) {
                    finishKtv(ktvScore / ktvTotal * 100.0);
                }
            }
            /* 只有自然放完才自动切歌；手动停过的话 manualStop 一直是 true，
             * 等用户再点播放（playAt 会重置），免得停了还乱跳。 */
            if (modeSwitching || guideSwitching) {
                long start = guideSwitching ? guideSwitchStart : modeSwitchStart;
                if (System.currentTimeMillis() - start > 30000) {
                    debugLog("  [tick] 切换标志超时(30s)，自动解除 modeSwitching=" + modeSwitching + " guideSwitching=" + guideSwitching);
                    modeSwitching = false;
                    guideSwitching = false;
                } else {
                    debugLog("  [tick] st=0 但切换标志=true, 不切歌");
                }
            } else if (currentIndex >= 0 && !manualStop && !playFailed && !transcoding
                       && !transposeBusy && !(vocalWorking || instWorking || karaWorking) && !ktvFinishPending
                       && System.currentTimeMillis() > suppressAutoAdvanceUntil) {
                /* X5：定时「播完当前曲停止」优先于自动切歌 */
                if (sleepMode == 1) {
                    debugLog("  [tick] 定时·播完当前曲 -> doSleepStop()");
                    doSleepStop();
                } else {
                    debugLog("  [tick] !!! st=0, currentIndex=" + currentIndex + ", manualStop=" + manualStop + ", playFailed=" + playFailed
                            + ", vocalWorking=" + vocalWorking + " -> autoAdvance() 切歌!");
                    autoAdvance();
                }
            }
        }
        /* X1 迷你播放器增强：实时同步进度条 + 播放按钮（可见时每 tick 刷新） */
        if (miniWin != null && miniWin.isVisible()) {
            if (!miniDraggingBar) {
                long md = AudioEngine.getDuration();
                miniBar.setProgress(AudioEngine.getPosition(), md);
            }
            if (st != miniLastSt) {
                miniLastSt = st;
                if (miniPlayBtn != null) miniPlayBtn.setIconType(st == 1 ? RoundIconButton.IconType.PAUSE : RoundIconButton.IconType.PLAY);
            }
        }
    }

    /* ---------- 歌词 ---------- */
    private void loadLyrics(Song s) {
        lrcModel.clear();
        setLrcTitle("歌词 · " + s.display());
        File lrc = lrcFileFor(s.path);
        if (lrc == null || !lrc.exists()) {
            setLrcTitle("歌词 · 暂无，正在联网搜索…");
            if (lyricOverlay != null && lyricOverlay.isOn()) lyricOverlay.setLines(new ArrayList<LrcLine>());
            tryAutoFetchLyric(s);   /* 本地没有歌词时自动联网拉取 */
            return;
        }
        List<LrcLine> lines = parseLrc(lrc);
        for (LrcLine l : lines) lrcModel.addElement(l);
        if (sideLrcPanel != null) sideLrcPanel.setLines(lines);   /* 右侧歌词同步 */
        /* AI 翻译：读 .tr.lrc，没有就后台翻译 */
        transLines.clear();
        File tr = new File(lrc.getAbsolutePath().replaceAll("\\.lrc$", ".tr.lrc"));
        if (tr.exists()) {
            List<LrcLine> tl = parseLrc(tr);
            for (LrcLine l : tl) transLines.add(l.text);
            while (transLines.size() < lrcModel.size()) transLines.add("");
        } else {
            startLyricTranslate(lrc.getAbsolutePath(), s);
        }
        if (sideLrcPanel != null) sideLrcPanel.setTrans(transLines);   /* 右侧翻译同步 */
        if (npKtvLrc != null) npKtvLrc.setLines(lines, transLines);    /* 大播放页滚动歌词同步 */
        if (npLrcModel != null) {
            npLrcModel.clear();
            for (int i = 0; i < lrcModel.size(); i++) npLrcModel.addElement(lrcModel.get(i));
        }
        if (lines.isEmpty()) setLrcTitle("歌词 · 文件为空");
        else checkLrcMismatch(s, lines);
        if (lyricOverlay != null && lyricOverlay.isOn()) {
            lyricOverlay.setLines(lines);
        }
    }

    /** 歌词错配检测：最后一句时间跟歌曲时长差太多（>40%）就提示用声纹匹配 */
    private void checkLrcMismatch(Song s, List<LrcLine> lines) {
        try {
            if (s.duration <= 0 || lines == null || lines.isEmpty()) return;
            double lastMs = 0;
            for (LrcLine l : lines) if (l.timeMs > lastMs) lastMs = l.timeMs;
            if (lastMs < 1000) return;
            double durMs = s.duration * 1000;
            if (lastMs < durMs * 0.6 || lastMs > durMs * 1.4) {
                statusLabel.setText("歌词疑似不匹配（时长差异大），点『声纹』可用音频指纹自动对齐");
            }
        } catch (Exception ignored) {}
    }

    /** AI 歌词翻译：后台调 Python 翻译 .lrc，完成后重新加载 */
    private void startLyricTranslate(String lrcPath, Song s) {
        if (translatingLyric) return;   /* 防重入：翻译进行中不再启动（否则失败会无限循环重载歌词） */
        translatingLyric = true;
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() {
                try {
                    Process p = new ProcessBuilder(PYTHON, TRANSLATOR, lrcPath)
                            .redirectErrorStream(true).start();
                    readAll(p.getInputStream());
                    return p.waitFor();
                } catch (Exception e) { return -99; }
            }
            @Override protected void done() {
                translatingLyric = false;
                /* 只有翻译文件真的生成了才重载歌词；翻译失败不重载，
                 * 避免「重载→又缺翻译→又启动翻译」的死循环把歌词高亮反复重置。 */
                File tr = new File(lrcPath.replaceAll("\\.lrc$", ".tr.lrc"));
                if (!tr.exists()) return;
                if (currentIndex >= 0 && currentIndex < songs.size()
                        && songs.get(currentIndex).path.equals(s.path)) {
                    loadLyrics(s);
                }
            }
        }.execute();
    }

    private static boolean hasCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '一' && c <= '鿿') return true;
        }
        return false;
    }

    /** 自动联网搜索歌词：每首歌只尝试一次，成功后回填并刷新 */
    private void tryAutoFetchLyric(Song s) {
        String title = s.title.isEmpty() ? new File(s.path).getName() : s.title;
        String key = s.path + "|" + title;
        if (lyricFetchKey.equals(key)) return;   /* 这首已经试过了 */
        lyricFetchKey = key;
        final String outPath = (s.path.lastIndexOf('.') > 0
                ? s.path.substring(0, s.path.lastIndexOf('.')) : s.path) + ".lrc";
        new SwingWorker<Integer, Void>() {
            @Override
            protected Integer doInBackground() {
                try {
                    Process p = new ProcessBuilder(PYTHON, FETCHER, title, s.artist, outPath)
                            .redirectErrorStream(true).start();
                    readAll(p.getInputStream());
                    return p.waitFor();
                } catch (Exception e) {
                    return -99;
                }
            }
            @Override
            protected void done() {
                try {
                    int code = get();
                    /* 可能已切歌：只刷新当前仍在播的这首 */
                    Song cur = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
                    if (cur == null || !cur.path.equals(s.path)) return;
                    if (code == 0) {
                        loadLyrics(s);   /* 重新读取新下载的 .lrc */
                        statusLabel.setText("已自动下载歌词：" + s.display());
                    } else if (code == 1) {
                        setLrcTitle("歌词 · 未找到（可点'搜歌词'手动搜索）");
                    } else {
                        setLrcTitle("歌词 · 联网获取失败（检查网络后点'搜歌词'重试）");
                    }
                } catch (Exception ignored) {
                }
            }
        }.execute();
    }

    /** 手动搜索歌词：弹窗让用户确认歌名/歌手，覆盖写入同名 .lrc */
    private void manualSearchLyric() {
        Song s = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
        String defTitle = s != null && !s.title.isEmpty() ? s.title : "";
        String defArtist = s != null ? s.artist : "";
        String title = (String) JOptionPane.showInputDialog(frame,
                "输入歌名（可直接改）：", "搜索歌词", JOptionPane.PLAIN_MESSAGE, null, null, defTitle);
        if (title == null || title.trim().isEmpty()) return;
        String artist = (String) JOptionPane.showInputDialog(frame,
                "输入歌手（可不填）：", "搜索歌词", JOptionPane.PLAIN_MESSAGE, null, null, defArtist);
        if (artist == null) return;
        if (s == null) {
            statusLabel.setText("当前没有播放的歌曲，无法保存歌词");
            return;
        }
        final String outPath = (s.path.lastIndexOf('.') > 0
                ? s.path.substring(0, s.path.lastIndexOf('.')) : s.path) + ".lrc";
        final Song fs = s;
        final String ft = title.trim(), fa = artist.trim();
        final long songDur = (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) ? AudioEngine.getDuration() : 0;
        setLrcTitle("歌词 · 正在搜索…");
        new SwingWorker<Integer, Void>() {
            @Override
            protected Integer doInBackground() {
                try {
                    /* 2.0 智能补全：把歌曲时长传给脚本，纯文本歌词自动补时间轴 */
                    Process p = new ProcessBuilder(PYTHON, FETCHER, ft, fa, outPath,
                            "--dur", String.valueOf(songDur / 1000L))
                            .redirectErrorStream(true).start();
                    readAll(p.getInputStream());
                    return p.waitFor();
                } catch (Exception e) {
                    return -99;
                }
            }
            @Override
            protected void done() {
                try {
                    int code = get();
                    Song cur = (currentIndex >= 0 && currentIndex < songs.size()) ? songs.get(currentIndex) : null;
                    if (cur == null || !cur.path.equals(fs.path)) return;
                    if (code == 0) {
                        loadLyrics(fs);
                        statusLabel.setText("歌词已下载：" + fs.display());
                    } else if (code == 1) {
                        setLrcTitle("歌词 · 未找到这首歌的歌词");
                    } else {
                        setLrcTitle("歌词 · 搜索失败（网络问题）");
                    }
                } catch (Exception ignored) {
                }
            }
        }.execute();
    }

    private File lrcFileFor(String songPath) {
        int dot = songPath.lastIndexOf('.');
        if (dot <= 0) return null;   /* 无扩展名防御，避免 substring 越界 */
        String base = songPath.substring(0, dot);
        File f = new File(base + ".lrc");
        if (f.exists()) return f;
        return null;
    }

    static List<LrcLine> parseLrc(File f) {
        List<LrcLine> out = new ArrayList<>();
        Pattern p = Pattern.compile("\\[(\\d{1,2}):(\\d{1,2})(?:\\.(\\d{1,3}))?\\]");
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
            String content = new String(bytes, detectCharset(bytes));
            BufferedReader r = new BufferedReader(new StringReader(content));
            String line;
            while ((line = r.readLine()) != null) {
                Matcher m = p.matcher(line);
                String text = p.matcher(line).replaceAll("").trim();
                if (text.isEmpty()) continue;
                while (m.find()) {
                    long mm = Long.parseLong(m.group(1));
                    long ss = Long.parseLong(m.group(2));
                    long frac = m.group(3) == null ? 0 : Long.parseLong(m.group(3));
                    int digits = m.group(3) == null ? 0 : m.group(3).length();
                    double ms = mm * 60000 + ss * 1000 + frac * (digits == 2 ? 10 : digits == 1 ? 100 : 1);
                    out.add(new LrcLine((long) ms, text));
                }
            }
        } catch (Exception ignored) {}
        out.sort((a, b) -> Long.compare(a.timeMs, b.timeMs));
        return out;
    }

    /** 歌词编码自动判断：有 BOM 按 BOM，没有就严格试 UTF-8，不行再试 GBK（老歌词多半 GBK，防乱码） */
    static String detectCharset(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) return "UTF-8";
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) return "UTF-16LE";
        try {
            java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            dec.decode(java.nio.ByteBuffer.wrap(b));
            return "UTF-8";
        } catch (java.nio.charset.CharacterCodingException e) {
            return "GBK";
        }
    }

    private void syncLyrics(long pos) {
        pos -= lyricOffsetMs;   /* 歌词偏移：正值整体延后（治偏快），负值提前 */
        int n = lrcModel.size();
        if (n == 0) return;
        int idx = 0;
        for (int i = n - 1; i >= 0; i--) {
            if (lrcModel.get(i).timeMs <= pos) { idx = i; break; }
        }
        lrcCurIdx = idx;
        if (idx != lastLogIdx) {
            lrcLog("idx " + lastLogIdx + " -> " + idx + ", rawPos=" + (pos + lyricOffsetMs) + ", smoothPos=" + pos
                    + ", size=" + lrcModel.size());
            lastLogIdx = idx;
        } else if (pos - lastHeartbeat > 10000) {
            /* idx 没变但时间在走：10 秒心跳，确认同步还在跑（排除歌词 timeMs 问题） */
            lastHeartbeat = pos;
            lrcLog("heartbeat pos=" + pos + " idx=" + idx + " size=" + lrcModel.size());
        }
        if (sideLrcPanel != null) sideLrcPanel.setCurIdx(idx);
        lrcChars = karaokeChars(pos, idx);
        /* 桌面歌词同步（连续滚动 + 逐字进度） */
        if (lyricOverlay != null && lyricOverlay.isOn()) {
            lyricOverlay.update(idx, lineProgress(pos, idx), lrcChars);
        }
        updateNpLrc(idx, pos, lrcChars);
    }

    /** 当前行在句内的进度（0~1） */
    private double lineProgress(long pos, int idx) {
        if (idx < 0 || idx >= lrcModel.size()) return 0;
        LrcLine cur = lrcModel.get(idx);
        long t0 = cur.timeMs;
        long t1 = (idx + 1 < lrcModel.size()) ? lrcModel.get(idx + 1).timeMs : t0 + 8000;
        if (t1 <= t0) t1 = t0 + 8000;
        return Math.max(0.0, Math.min(1.0, (pos - t0) / (double) (t1 - t0)));
    }

    /** 逐字进度：返回当前行已唱字数（小数，-1=行未开始，>len=整行亮） */
    private double karaokeChars(long pos, int idx) {
        if (idx < 0 || idx >= lrcModel.size()) return -1;
        LrcLine cur = lrcModel.get(idx);
        long t0 = cur.timeMs;
        long t1 = (idx + 1 < lrcModel.size()) ? lrcModel.get(idx + 1).timeMs : t0 + 8000;
        if (t1 <= t0) t1 = t0 + 8000;
        if (pos < t0) return -1;
        if (pos >= t1) return Integer.MAX_VALUE;
        double p = (pos - t0) / (double) (t1 - t0);
        return Math.max(0.0, Math.min(cur.text.length(), p * cur.text.length()));
    }

    /* ---------- 目录扫描（Python） ---------- */
    private void loadPlaylist(File f) {
        try {
            songs = parseSongs(f);
            listModel.clear();
            for (Song s : songs) listModel.addElement(s);
            applyFilter();
            statusLabel.setText("已加载上次音乐库：" + songs.size() + " 首");
            if (tableTitleRef != null) tableTitleRef.setText("本地音乐 · " + songs.size() + " 首");
            /* 2.1 优化·启动提速：指纹/响度缓存改后台加载，窗口先弹出来（数据就绪后自动生效） */
            new Thread(() -> {
                try {
                    loadFingerprints();
                    loadLoudness();
                } catch (Exception ignored) {}
            }, "cache-load").start();
            detectAllQualityAsync();   /* 后台识别音质并在列表标注 */
            startBatchBpmDetect();     /* 后台批量识别 BPM/调性（自动保存，打开列表即可见） */
            probeAllBitratesAsync();   /* 4.2：后台爬取每首歌真实码率，填进主界面「码率」列 */
            /* 4.2：启动后自动增量扫描上次目录，有新歌直接进库 */
            autoRescan();
        } catch (Exception e) {
            statusLabel.setText("上次音乐库加载失败：" + e.getMessage());
        }
    }

    private void chooseFolder() {
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("选择音乐文件夹");
        /* 默认打开本机"我的音乐"（不硬编码 D 盘，换机器也能用） */
        String home = System.getProperty("user.home", ".");
        File def = new File(new File(home), "Music");
        if (!def.exists()) def = new File(home);
        if (def.exists()) fc.setSelectedFile(def);
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        scanDir(fc.getSelectedFile().getAbsolutePath());
    }

    /* ================= 4.0.2：外站下载的 u0026 乱名清洗 ================= */
    /** 「容祖儿、、u0026薛之谦」→「容祖儿、薛之谦」；标签里的「\\u0026」同样处理。
     *  来由：下载器把分隔符 & 写成 JSON 转义 \u0026 却没还原，反斜杠又被文件名清洗换成了顿号，
     *  于是列表里满屏「uu0026周深」这种名字（换任何播放器都一样）。 */
    static String cleanUuName(String s) {
        return TextSanitizer.cleanName(s);
    }

    /** 名字里是否还带着 u0026 乱码（歌名/歌手/文件名任一命中即可） */
    static boolean isUuBroken(String s) {
        return s != null && s.toLowerCase().contains("u0026");
    }

    /** 一键修复「uu0026 乱名」：标签 + 文件名一起洗（多歌手合唱最常见），改完自动重扫歌库 */
    private void fixUuBrokenNames() {
        final String dir = lastScanDir;
        if (dir == null || dir.trim().isEmpty()) {
            statusLabel.setText("先在「文件 → 选择音乐文件夹」把歌库扫进来，再修复乱名");
            return;
        }
        int hits = 0;
        for (Song s : songs) {
            if (isUuBroken(new File(s.path).getName()) || isUuBroken(s.title) || isUuBroken(s.artist)) hits++;
        }
        if (hits == 0) {
            JOptionPane.showMessageDialog(frame, "歌库里没有发现 uu0026 乱名，不用修。",
                    "修复 uu0026 乱名", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int ok = JOptionPane.showConfirmDialog(frame,
                "发现 " + hits + " 首歌曲带 uu0026 乱码（多歌手合唱最常见）。\n\n"
              + "修复会把「容祖儿、、u0026薛之谦」还原成「容祖儿、薛之谦」，\n"
              + "标签和文件名一起改，同名的 .lrc 歌词跟着改名。只改名不删文件。\n\n"
              + "要现在修复吗？",
                "修复 uu0026 乱名", JOptionPane.YES_NO_OPTION);
        if (ok != JOptionPane.YES_OPTION) return;

        statusLabel.setText("正在修复 uu0026 乱名…");
        new SwingWorker<Integer, Void>() {
            @Override protected Integer doInBackground() throws Exception {
                Process p = new ProcessBuilder(PYTHON, NAME_FIXER, "--dir", dir, "--apply")
                        .redirectErrorStream(true).start();
                String out = readAll(p.getInputStream());
                p.waitFor();
                /* 只认最后一行 JSON：前面可能混着 mutagen/python 的提示 */
                String last = "";
                for (String line : out.split("\\R")) if (line.trim().startsWith("{")) last = line.trim();
                try {
                    com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(last).getAsJsonObject();
                    return (o.has("count") && !o.get("count").isJsonNull()) ? o.get("count").getAsInt() : 0;
                } catch (Exception e) {
                    return 0;
                }
            }
            @Override protected void done() {
                int n = 0;
                try { n = get(); } catch (Exception ignored) {}
                scanDir(lastScanDir);   /* 重扫：列表换成洗好的名字 */
                statusLabel.setText("乱名修复完成：处理 " + n + " 个文件，正在重新加载歌库…");
                setStatus("乱名修复完成：处理 " + n + " 个文件", 1);
            }
        }.execute();
    }

    private void scanDir(final String dir) {
        statusLabel.setText("正在扫描音乐库…");
        lastScanDir = dir;   /* 记录目录，下次启动自动增量扫 */
        saveState();
        new SwingWorker<List<Song>, Void>() {
            @Override
            protected List<Song> doInBackground() throws Exception {
                Process p = new ProcessBuilder(PYTHON, SCANNER, "--dir", dir, "--out", PLAYLIST)
                        .redirectErrorStream(true).start();
                String out = readAll(p.getInputStream());
                int code = p.waitFor();
                if (code != 0) throw new RuntimeException(out.length() > 200 ? out.substring(0, 200) : out);
                return parseSongs(new File(PLAYLIST));
            }
            @Override
            protected void done() {
                try {
                    List<Song> all = get();
                    /* 去重：同名 + 同时长视为同一首歌（不同路径只留一份） */
                    Set<String> seen = new HashSet<>();
                    List<Song> uniq = new ArrayList<>();
                    for (Song s : all) {
                        if (seen.add(s.title.toLowerCase() + "|" + s.duration)) uniq.add(s);
                    }
                    /* 记录正在播放曲目，去重后重建索引，避免 currentIndex 错位/越界 */
                    String playingPath = (currentIndex >= 0 && currentIndex < songs.size())
                            ? songs.get(currentIndex).path : null;
                    songs = uniq;
                    listModel.clear();
                    for (Song s : songs) listModel.addElement(s);
                    applyFilter();
                    int newIdx = -1;
                    if (playingPath != null) {
                        for (int i = 0; i < songs.size(); i++) {
                            if (songs.get(i).path.equals(playingPath)) { newIdx = i; break; }
                        }
                    }
                    currentIndex = newIdx;
                    statusLabel.setText("音乐库已加载：" + songs.size() + " 首（" + dir + "）"
                            + (uniq.size() < all.size() ? "，已去重 " + (all.size() - uniq.size()) + " 首" : ""));
                    if (songs.isEmpty()) statusLabel.setText("该文件夹没有找到音频文件");
                    detectAllQualityAsync();   /* 后台识别音质并在列表标注 */
                    startBatchBpmDetect();     /* 后台批量识别 BPM/调性（自动保存，打开列表即可见） */
                    probeAllBitratesAsync();   /* 4.2：新扫描的歌单同样后台爬码率 */
                } catch (Exception e) {
                    statusLabel.setText("扫描失败：" + e.getMessage());
                }
            }
        }.execute();
    }

    /** 4.2：启动后自动增量扫描上次目录，发现新歌直接追加进库，不打断播放、不重排列表 */
    private void autoRescan() {
        final String dir = lastScanDir;
        if (dir == null || dir.trim().isEmpty()) return;
        new SwingWorker<List<Song>, Void>() {
            @Override protected List<Song> doInBackground() throws Exception {
                File tmp = File.createTempFile("autoscan", ".txt", new File(System.getProperty("java.io.tmpdir")));
                try {
                    Process p = new ProcessBuilder(PYTHON, SCANNER, "--dir", dir, "--out", tmp.getAbsolutePath())
                            .redirectErrorStream(true).start();
                    readAll(p.getInputStream());
                    p.waitFor();
                    return parseSongs(tmp);
                } finally { tmp.delete(); }
            }
            @Override protected void done() {
                try {
                    List<Song> scanned = get();
                    Set<String> have = new HashSet<>();
                    for (Song s : songs) have.add(s.path);
                    int add = 0;
                    for (Song s : scanned) {
                        if (!have.contains(s.path)) { songs.add(s); add++; }
                    }
                    applyFilter();
                    if (add > 0) {
                        statusLabel.setText("自动扫描完成：发现新歌 " + add + " 首，已加入歌库（共 " + songs.size() + " 首）");
                        if (tableTitleRef != null) tableTitleRef.setText("本地音乐 · " + songs.size() + " 首");
                        probeAllBitratesAsync();   /* 新入的歌补码率 */
                    } else {
                        statusLabel.setText("自动扫描完成：没有新歌（" + songs.size() + " 首）");
                    }
                } catch (Exception ignored) {}
            }
        }.execute();
    }

    /* ---------- 播放记忆 ---------- */
    private volatile boolean savingState = false;   /* 异步保存节流：正在存的时候不重复触发 */
    private void saveState() {
        if (savingState) return;   /* 正在存就跳过，下一轮自动会补 */
        savingState = true;
        new Thread(() -> {
            try {
                Properties p = new Properties();
                p.setProperty("volume", String.valueOf(volumeSlider.getValue()));
                p.setProperty("bal", String.valueOf(balanceSlider.getValue()));
                p.setProperty("mode", playMode.name());
                p.setProperty("transpose", String.valueOf(ktvTranspose));   /* 4.0.1：变调值记忆，重启不丢 */
                p.setProperty("play_speed", String.valueOf(playSpeed));      /* 4.4：倍速记忆 */
                p.setProperty("np_spec", npSpecOn ? "1" : "0");             /* 4.0.1：大播放页频谱开关 */
                p.setProperty("np_mode_hide", npModeRowHidden ? "1" : "0"); /* 4.0.1：大播放页模式按钮行隐藏 */
                p.setProperty("smart_fx", smartFxOn ? "1" : "0");           /* 4.0.1 beta：智能音效开关 */
                p.setProperty("loudness", loudnessOn ? "1" : "0");           /* 4.1：响度统一开关记忆 */
                p.setProperty("fade_on", fadeOn ? "1" : "0");                 /* 4.3：淡入淡出开关记忆 */
                p.setProperty("djmix_on", djMixOn ? "1" : "0");               /* 4.3：自动串烧开关记忆 */
                p.setProperty("space_mode", String.valueOf(spaceMode));     /* 4.0.1 beta：空间音频档位 */
                p.setProperty("vocal_boost", String.valueOf(vocalBoostPct)); /* 人声/伴奏平衡度 0=伴奏 50=平衡 100=人声 */
                p.setProperty("rev_on", revOn ? "1" : "0");                 /* 4.1.4：专业混响台 */
                p.setProperty("rev_mode", String.valueOf(revMode));
                p.setProperty("rev_wet", String.valueOf(revWetPct));
                p.setProperty("rev_pre", String.valueOf(revPreMs));
                p.setProperty("rev_decay", String.valueOf(revDecaySec));
                p.setProperty("rev_damp", String.valueOf(revDampPct));
                p.setProperty("vc_on", vcOn ? "1" : "0");                 /* 4.2：人声打磨链开关 */
                p.setProperty("vc_de", String.valueOf(vcDeEsser));
                p.setProperty("vc_ex", String.valueOf(vcExciter));
                p.setProperty("vc_mouth", String.valueOf(vcMouth));
                p.setProperty("np_wallpaper", npWallpaperPathStr);           /* 4.0.1：大播放页壁纸路径 */
                p.setProperty("main_wallpaper", mainWallpaperPath);         /* 4.1.4：主界面壁纸路径 */
                for (int i = 0; i < 10; i++) p.setProperty("eq" + i, String.valueOf(eqSliders[i] != null ? (eqSliders[i] != null ? eqSliders[i].getValue() : 0) : 0));
                p.setProperty("theme", String.valueOf(Theme.themeIndex));
                p.setProperty("dark", Theme.dark ? "1" : "0");
                p.setProperty(QUALITY_KEY, String.valueOf(qualityIndex));
                p.setProperty("rt_master", String.valueOf(rtMasterLevel));   /* 4.2：实时母带档位记忆 */
                p.setProperty("scan_dir", lastScanDir == null ? "" : lastScanDir);   /* 4.2：记忆上次扫描目录，启动自动增量扫描 */
                p.setProperty("quality_auto", qualityAuto ? "1" : "0");
                p.setProperty("lrc_offset", String.valueOf(lyricOffsetMs));
                if (lyricOverlay != null && lyricOverlay.isOn()) {
                    p.setProperty("ly_overlay", "1");
                    p.setProperty("ly_lock", lyricOverlay.isLocked() ? "1" : "0");
                    Point loc = lyricOverlay.getLocation();
                    p.setProperty("ly_x", String.valueOf(loc.x));
                    p.setProperty("ly_y", String.valueOf(loc.y));
                }
                if (currentIndex >= 0 && currentIndex < songs.size()) {
                    p.setProperty("song", songs.get(currentIndex).path);
                    if (AudioEngine.AVAILABLE) {
                        p.setProperty("pos", String.valueOf(AudioEngine.getPosition()));
                    }
                }
                /* 播放器状态记忆升级：迷你窗 / 当前视图 / 环境音 */
                p.setProperty("mini_open", miniVisible ? "1" : "0");
                p.setProperty("view", String.valueOf(viewState));
                /* 4.0.1 加强记忆：搜索词 + BPM 筛选状态 */
                if (searchField != null) p.setProperty("search", searchField.getText());
                p.setProperty("bpm_filter", String.valueOf(bpmFilterMode));
                try {
                    if (ambience.isOn()) {
                        p.setProperty("amb_type", String.valueOf(ambience.type()));
                        p.setProperty("amb_vol", String.valueOf(ambienceVolume));
                    }
                } catch (Exception ignored) {}
                /* 用户拖好的歌曲列表列宽（重启恢复布局） */
                if (songTable != null) {
                    StringBuilder cols = new StringBuilder();
                    for (int i = 0; i < songTable.getColumnModel().getColumnCount(); i++) {
                        if (i > 0) cols.append(',');
                        cols.append(songTable.getColumnModel().getColumn(i).getWidth());
                    }
                    p.setProperty("song_cols", cols.toString());
                }
                /* 2.1 功能②：窗口大小/位置记忆 */
                try {
                    java.awt.Rectangle fb = frame.getBounds();
                    p.setProperty("win_x", String.valueOf(fb.x));
                    p.setProperty("win_y", String.valueOf(fb.y));
                    p.setProperty("win_w", String.valueOf(fb.width));
                    p.setProperty("win_h", String.valueOf(fb.height));
                } catch (Exception ignored) {}
                try (OutputStream out = new FileOutputStream(CONFIG)) {
                    p.store(out, "3-lang music player state");
                }
            } catch (Exception ignored) {
            } finally {
                savingState = false;
            }
        }).start();
    }

    private void restoreState() {
        File cf = new File(CONFIG);
        if (!cf.exists()) return;   /* 4.0.1：去掉 songs.isEmpty() 前置——播放模式/音量/主题/EQ 等不依赖歌库，即使歌库用「选择音乐文件夹」加载也应恢复；上次歌曲恢复部分对空歌库天然跳过 */
        try {
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(cf)) {
                p.load(in);
            }
            /* 2.1 功能②：恢复窗口大小/位置（防屏幕外/过小） */
            try {
                int ww = Integer.parseInt(p.getProperty("win_w", "0"));
                int wh = Integer.parseInt(p.getProperty("win_h", "0"));
                if (ww >= 600 && wh >= 400) {
                    int wx = Integer.parseInt(p.getProperty("win_x", "0"));
                    int wy = Integer.parseInt(p.getProperty("win_y", "0"));
                    java.awt.Rectangle sb = frame.getGraphicsConfiguration().getBounds();
                    if (wx + 100 < sb.x + sb.width && wy + 100 < sb.y + sb.height && wx + ww > sb.x - 200 && wy + wh > sb.y - 200) {
                        frame.setBounds(wx, wy, ww, wh);
                    }
                }
            } catch (Exception ignored) {}
            /* 恢复音量 / 声道平衡 / 均衡器 / 播放模式 */
            /* 恢复主题：默认 4=专业深灰；深浅模式默认深色（3.0 专业风） */
            try {
                Theme.setDark(!"0".equals(p.getProperty("dark", "0")));
                Theme.setTheme(Integer.parseInt(p.getProperty("theme", "0")));
                refreshThemeAll(frame.getContentPane());
            } catch (Exception ignored) {}
            try {
                volumeSlider.setValue(Integer.parseInt(p.getProperty("volume", "80")));
                balanceSlider.setValue(Integer.parseInt(p.getProperty("bal", "0")));
                if (AudioEngine.AVAILABLE) {
                    applyVolume();
                    AudioEngine.setBalance(balanceSlider.getValue());
                }
            } catch (Exception ignored) {}
            for (int i = 0; i < 10; i++) {
                try {
                    if (eqSliders[i] != null) eqSliders[i].setValue(Integer.parseInt(p.getProperty("eq" + i, "0")));
                } catch (Exception ignored) {}
            }
            /* 4.0.1：大播放页壁纸 + 频谱开关恢复 */
            try {
                String wp = p.getProperty("np_wallpaper", "");
                npWallpaperPathStr = wp;
                if (!wp.isEmpty()) {
                    java.io.File wf = new java.io.File(wp);
                    if (wf.exists()) npWallpaper = new javax.swing.ImageIcon(wp).getImage();
                }
            } catch (Exception ignored) {}
            /* 4.1.4：主界面壁纸恢复 */
            try {
                String mwp = p.getProperty("main_wallpaper", "");
                mainWallpaperPath = mwp;
                if (!mwp.isEmpty() && bgPanel != null) {
                    java.io.File wf = new java.io.File(mwp);
                    if (wf.exists()) bgPanel.setWallpaper(new javax.swing.ImageIcon(mwp).getImage());
                }
            } catch (Exception ignored) {}
            try {
                npModeRowHidden = "1".equals(p.getProperty("np_mode_hide", "1"));   /* 4.1.2：默认隐藏模式按钮行 */
            } catch (Exception ignored) {}
            try {
                smartFxOn = "1".equals(p.getProperty("smart_fx", "0"));   /* 4.0.1 beta：智能音效恢复（默认关） */
                if (smartFxBtn != null) smartFxBtn.setText(smartFxOn ? "AI 调音 开" : "AI 调音 关");
            } catch (Exception ignored) {}
            try {
                loudnessOn = "1".equals(p.getProperty("loudness", "1"));   /* 4.1：响度统一开关恢复（默认开） */
                if (loudBtn != null) {
                    loudBtn.setText(loudnessOn ? "响度 自动" : "响度 关");
                    loudBtn.setForeground(loudnessOn ? C_ACCENT : C_SUB);
                }
                applyVolume();
            } catch (Exception ignored) {}
            try {
                fadeOn = !"0".equals(p.getProperty("fade_on", "1"));   /* 4.3：淡入淡出（默认开） */
                djMixOn = "1".equals(p.getProperty("djmix_on", "0"));  /* 4.3：自动串烧（默认关） */
                refreshFadeBtns();
            } catch (Exception ignored) {}
            try {
                spaceMode = Integer.parseInt(p.getProperty("space_mode", "0"));  /* 4.0.1 beta：空间音频恢复 */
                if (spaceMode < 0 || spaceMode >= SPACE_NAMES.length) spaceMode = 0;
                if (spaceBtn != null) spaceBtn.setText(spaceMode == 0 ? "空间音频" : "空间 " + SPACE_NAMES[spaceMode]);
                if (spaceMode != 0) applySpaceMode();   /* 启动即应用恢复的空间档位 */
            } catch (Exception ignored) {}
            try {
                vocalBoostPct = Integer.parseInt(p.getProperty("vocal_boost", "50"));  /* 人声/伴奏平衡度恢复，默认平衡原声 */
                if (vocalBoostPct < 0 || vocalBoostPct > 100) vocalBoostPct = 50;
            } catch (Exception ignored) {}
            /* 4.1.4：专业混响台参数恢复，启动即下发内核 */
            try {
                revOn = "1".equals(p.getProperty("rev_on", "0"));
                revMode = Integer.parseInt(p.getProperty("rev_mode", "1"));
                if (revMode < 0 || revMode >= REV_NAMES.length) revMode = 1;
                revWetPct = Integer.parseInt(p.getProperty("rev_wet", "35"));
                revPreMs = Integer.parseInt(p.getProperty("rev_pre", "15"));
                revDecaySec = Double.parseDouble(p.getProperty("rev_decay", "2.4"));
                revDampPct = Integer.parseInt(p.getProperty("rev_damp", "30"));
                if (revWetPct < 0 || revWetPct > 100) revWetPct = 35;
                if (revPreMs < 0 || revPreMs > 80) revPreMs = 15;
                if (revDecaySec < 0.3 || revDecaySec > 8.0) revDecaySec = 2.4;
                if (revDampPct < 0 || revDampPct > 100) revDampPct = 30;
                applyReverbParams();
            } catch (Exception ignored) {}
            /* 4.2：恢复人声打磨链开关与三档强度（0~100 钳制），重算偏移并下发内核 */
            try {
                vcOn = "1".equals(p.getProperty("vc_on", "0"));
                vcDeEsser = Math.max(0, Math.min(100, Integer.parseInt(p.getProperty("vc_de", "0"))));
                vcExciter = Math.max(0, Math.min(100, Integer.parseInt(p.getProperty("vc_ex", "0"))));
                vcMouth = Math.max(0, Math.min(100, Integer.parseInt(p.getProperty("vc_mouth", "0"))));
                computeVocalChainEQ();
                pushEQToEngine();
            } catch (Exception ignored) {}
            /* 恢复音质档位（标准/HQ/SQ/HiFi）与自动跟随开关 */
            try {
                int q = Integer.parseInt(p.getProperty(QUALITY_KEY, "3"));
                if (q >= 0 && q < QUALITY_NAMES.length) applyQuality(q, false);
            } catch (Exception ignored) {}
            try {
                qualityAuto = !"0".equals(p.getProperty("quality_auto", "1"));
                if (qualityBtn != null) qualityBtn.setText(qualityAuto ? "音质 自动" : "音质 " + QUALITY_NAMES[qualityIndex]);
            } catch (Exception ignored) {}
            /* 恢复实时母带档位（0关 1轻 2中 3强） */
            try {
                rtMasterLevel = Math.max(0, Math.min(4, Integer.parseInt(p.getProperty("rt_master", "0"))));
                applyRealtimeMaster(false);
            } catch (Exception ignored) {}
            /* 记忆上次扫描目录：下次启动自动增量扫，有新歌自动进库 */
            lastScanDir = p.getProperty("scan_dir", "");
            if (lastScanDir != null && lastScanDir.trim().isEmpty()) lastScanDir = null;
            try {
                playMode = PlayMode.valueOf(p.getProperty("mode", "SEQUENCE"));
            } catch (Exception ignored) {}
            modeBtn.setText(modeLabel());
            try {
                int tp = Integer.parseInt(p.getProperty("transpose", "0"));   /* 4.0.1：恢复变调值（±12），重启/部署后不丢 */
                if (tp < -12 || tp > 12) tp = 0;
                ktvTranspose = tp;
            } catch (Exception ignored) {}
            try {
                double sp = Double.parseDouble(p.getProperty("play_speed", "1.0"));   /* 4.4：倍速恢复 */
                if (sp < 0.5 || sp > 2.0) sp = 1.0;
                playSpeed = sp;
                refreshSpeedBtn();
            } catch (Exception ignored) {}
            try {
                lyricOffsetMs = Integer.parseInt(p.getProperty("lrc_offset", "0"));
            } catch (Exception ignored) {}

            /* 恢复桌面歌词（位置/锁定/开关） */
            if ("1".equals(p.getProperty("ly_overlay"))) {
                if (lyricOverlay == null) lyricOverlay = new LyricOverlay();
                try {
                    int x = Integer.parseInt(p.getProperty("ly_x", "0"));
                    int y = Integer.parseInt(p.getProperty("ly_y", "0"));
                    lyricOverlay.moveTo(x, y);
                } catch (Exception ignored) {}
                lyricOverlay.setLocked("1".equals(p.getProperty("ly_lock", "0")));
                lyricOverlay.showOverlay();
                lyricBtn.setText("歌词已开");
            }

            /* 播放器状态记忆升级：恢复上次视图 */
            try {
                int v = Integer.parseInt(p.getProperty("view", "0"));
                if (v == 1) showRecentView();
                else if (v == 2) showSplitView();
                else if (v == 3) showAiView();
                else if (v == 4) showFavView();
                else if (v == 6) showSmartView();
            } catch (Exception ignored) {}
            /* 恢复环境音（类型 + 音量） */
            try {
                if (p.getProperty("amb_type") != null) {
                    int t = Integer.parseInt(p.getProperty("amb_type"));
                    int v = Integer.parseInt(p.getProperty("amb_vol", "50"));
                    if (t > 0 && t < AmbienceEngine.NAMES.length) {
                        ambienceVolume = v;
                        ambience.start(t, v);
                        if (ambienceBtn != null) ambienceBtn.setText("环境音·" + AmbienceEngine.NAMES[t]);
                    }
                }
            } catch (Exception ignored) {}
            /* 4.0.1 加强记忆：恢复搜索词（并触发过滤，真正恢复列表） */
            if (searchField != null) {
                String sw = p.getProperty("search", "");
                if (sw != null && !sw.isEmpty()) {
                    searchField.setText(sw);
                    applyFilter();
                }
            }
            /* 4.0.1 加强记忆：恢复 BPM 筛选状态 */
            try {
                int bf = Integer.parseInt(p.getProperty("bpm_filter", "0"));
                if (bf >= 0 && bf <= 3 && bpmFilterBox != null) {
                    bpmFilterMode = bf;
                    bpmFilterBox.setSelectedIndex(bf);   /* 触发 applyFilter 同步列表 */
                }
            } catch (Exception ignored) {}

            /* V4.0：不再恢复迷你窗（默认不出现，点「迷你」按钮才打开） */

            String song = p.getProperty("song");
            long pos = Long.parseLong(p.getProperty("pos", "0"));
            if (song == null) return;
            for (int i = 0; i < songs.size(); i++) {
                if (songs.get(i).path.equals(song)) {
                    statusLabel.setText("正在恢复上次播放位置…");
                    pendingSeekMs = pos;
                    playAt(i);
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    /* ---------- 播放 ---------- */
    /** 高亮歌曲行（在表格当前数据源里按 Song 对象定位，过滤后也能对齐） */
    private void highlightRow(int songsIdx) {
        if (songTable == null || songTableModel == null) return;
        if (songsIdx < 0 || songsIdx >= songs.size()) return;
        Song target = songs.get(songsIdx);
        int modelRow = songTableModel.indexOf(target);
        if (modelRow < 0) return;
        int row = songTable.convertRowIndexToView(modelRow);   /* 4.1.4：排序后 model→view 转换 */
        if (row < 0) return;
        songTable.setRowSelectionInterval(row, row);
        Rectangle rc = songTable.getCellRect(row, 0, true);
        songTable.scrollRectToVisible(rc);
    }

    /** 播放当前视图（viewBase）全部歌曲：从第一首开始顺序播放 */
    private void playAllVisible() {
        if (viewBase == null || viewBase.isEmpty()) {
            statusLabel.setText("列表为空，先添加歌曲");
            return;
        }
        int idx = songs.indexOf(viewBase.get(0));
        if (idx >= 0) playAt(idx);
        else statusLabel.setText("当前列表没有可播放的歌曲");
    }

    private void playAt(int idx) {
        if (!AudioEngine.AVAILABLE) {
            JOptionPane.showMessageDialog(frame, "C 音频引擎未加载，无法播放", "错误", JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (idx < 0 || idx >= songs.size()) return;
        final int gen = ++playGen;   /* 4.0.1：本次切歌的世代号——异步转码/变调完成后凭它判断是否已被更新的切歌取代 */
        currentIndex = idx;
        highlightRow(idx);
        Song s = songs.get(idx);
        manualStop = false;
        playFailed = false;
        closeKtv();   /* 切歌退出 KTV 评分 */
        frame.setTitle("♪ " + s.display() + " — 聆境");
        statusLabel.setText("准备播放：" + s.display());
        bottomTitle.setText(s.title.isEmpty() ? s.path : s.title);
        bottomArtist.setText(s.artist.isEmpty() ? "聆境" : s.artist);
        /* 切歌同步刷新沉浸式大播放页（标题/封面/按钮），避免两处显示不一致 */
        if (npTitle != null) npTitle.setText(s.display());
        refreshNpCover();
        refreshNpButtons();
        loadLyrics(s);
        loadCover(s);
        setPlayIcons(RoundIconButton.IconType.PAUSE);
        refreshMiniPlayer();   /* 切歌同步迷你悬浮窗 */
        autoApplyQualityFor(s);   /* 切歌自动匹配音质档位（自动跟随开启时） */
        if (hifiOn) {   /* HiFi 直通跨歌保持旁路：补偿层清零、EQ 平直、效果置 0 */
            java.util.Arrays.fill(qualityEQ, 0);
            java.util.Arrays.fill(vocalChainEQ, 0);
            applyPreset(6);
            if (AudioEngine.AVAILABLE) AudioEngine.setEffect(0);
        }
        updateHifiSpecLabel();
        applySmartFx(s);          /* 4.0.1 beta：智能音效——切歌按 BPM 自动匹配（缓存命中立即生效） */
        detectBpmAsync(s);        /* 后台检测 BPM（numpy 自相关，结果缓存） */
        refreshNpBpm(s);
        detectFingerprintAsync(s, null);   /* 后台惰性提取音频指纹（声纹对齐用，仅首次） */
        detectLoudnessAsync(s);            /* 后台测响度（测完自动应用增益，音量拉齐） */
        fadeFactor = fadeOn ? 0.0 : 1.0;   /* 4.3：新歌从头淡入（关掉时直接满音量） */
        lastFadeSetVol = -1;
        /* 4.4：倍速开启且没进分离/变调模式 → 播 atempo 变速版（音高不变），从头开始 */
        if (playSpeed != 1.0 && !vocalMode && !instMode && !karaMode && ktvTranspose == 0) {
            startSpeedPlay(s, playSpeed, -1, gen);
            return;
        }
        activeSpeedRate = 1.0;

        if ("wav".equalsIgnoreCase(s.format) || "mp3".equalsIgnoreCase(s.format) || "flac".equalsIgnoreCase(s.format)) {
            /* C 内核已支持 MP3/FLAC 直接解码（dr_mp3/dr_flac），不再 ffmpeg 转 WAV */
            int r = AudioEngine.play(s.path);
            if (r != 0) {
                statusLabel.setText("播放失败：" + AudioEngine.errMsg(r));
                playFailed = true;
                opLog("播放失败：" + s.display());
            }
            else {
                statusLabel.setText("正在播放：" + s.display());
                currentPlayingPath = s.path;   /* 4.0.1：记录当前播放文件 */
                doPendingSeek();
                MusicPlayerDB.recordPlayAsync(s.path, s.title, s.artist, s.duration);
                opLog("播放：" + s.display());
            }
            applyVolume();
            AudioEngine.setBalance(balanceSlider.getValue());
            for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
            /* 4.0.1：全局变调模式 —— 切歌后自动给新歌应用当前变调（变调跨歌保留） */
            if (ktvTranspose != 0) {
                playNormalTranspose(s, ktvTranspose);
                return;   /* 变调版已接管播放（内部同位置续播），跳过自动分离 */
            }
            maybeAutoVocalBoost(s);   /* 人声/伴奏平衡（非平衡档且 vocal/伴奏缓存齐全时播混音版） */
            maybeAutoVocal(s);
            maybeAutoInstrumental(s);
            maybeAutoKaraoke(s);
        } else {
            final String cache = cacheName(s.path);
            statusLabel.setText("转码中：" + s.display() + " …");
            transcoding = true;   /* 转码完成前禁止 tick 自动切歌，否则会连环跳歌 */
            opLog("转码开始：" + s.display());
            new SwingWorker<Integer, Void>() {
                @Override
                protected Integer doInBackground() {
                    try {
                        new File(CACHE_DIR).mkdirs();   /* 缓存目录不存在先创建，否则 ffmpeg 输出失败 */
                        Process p = new ProcessBuilder(PYTHON, TRANSCODER, "--in", s.path, "--out", cache, "--ffmpeg", FFMPEG)
                                .redirectErrorStream(true).start();
                        String out = readAll(p.getInputStream());
                        return p.waitFor();
                    } catch (Exception e) {
                        return -99;
                    }
                }
                @Override
                protected void done() {
                    try {
                        if (gen != playGen) { transcoding = false; return; }   /* 4.0.1：转码期间用户又切了歌——丢弃过期结果，别把旧歌播出来 */
                        int code = get();
                        if (code != 0) {
                            statusLabel.setText("转码失败（" + s.display() + "），错误码 " + code);
                            opLog("转码失败：" + s.display() + " 错误码 " + code);
                            playFailed = true;
                            transcoding = false;
                            return;
                        }
                        int r = AudioEngine.play(cache);
                        transcoding = false;
                        if (r != 0) {
                            statusLabel.setText("播放失败：" + AudioEngine.errMsg(r));
                            playFailed = true;
                        }
                        else {
                            statusLabel.setText("正在播放：" + s.display());
                            currentPlayingPath = cache;   /* 4.0.1：记录当前播放文件 */
                            doPendingSeek();
                            MusicPlayerDB.recordPlayAsync(s.path, s.title, s.artist, s.duration);
                            opLog("转码完成并播放：" + s.display());
                        }
                        applyVolume();
                        AudioEngine.setBalance(balanceSlider.getValue());
                        for (int i = 0; i < 10; i++) AudioEngine.setEQ(i, Math.max(-12, Math.min(12, (eqSliders[i] != null ? eqSliders[i].getValue() : 0) + qualityEQ[i] + vocalChainEQ[i])));
        syncMixEqFromMain();   /* 4.0.1：主界面 EQ 变化同步混音台推子 */
                        /* 4.0.1：全局变调模式 —— 转码完成后自动给新歌应用当前变调 */
                        if (ktvTranspose != 0) {
                            playNormalTranspose(s, ktvTranspose);
                            return;   /* 变调版已接管播放，跳过自动分离 */
                        }
                        maybeAutoVocalBoost(s);   /* 人声/伴奏平衡（转码完成后同样生效） */
                        maybeAutoVocal(s);
                        maybeAutoInstrumental(s);
                        maybeAutoKaraoke(s);
                    } catch (Exception e) {
                        transcoding = false;
                        statusLabel.setText("转码异常：" + e.getMessage());
                    }
                }
            }.execute();
        }
        /* 引擎 4.0 大3：音频 IO 调度层——后台预转码下一首，切歌时缓存就绪秒开 */
        schedulePreload(idx);
    }

    /* ---- 引擎 4.0 大3：音频 IO 调度层 ----
     * 单线程后台调度器：播放时异步预转码列表下一首到缓存 WAV（wav 直播无需转码；
     * 已缓存/已在预载/列表尽头自动跳过），切歌时 AudioEngine 直接读缓存，消除首播转码卡顿。 */
    private final java.util.concurrent.ExecutorService ioScheduler = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile String ioPreloading = null;   /* 正在预载的歌曲路径（幂等去重） */

    private void schedulePreload(int idx) {
        if (!AudioEngine.AVAILABLE) return;
        final int next = idx + 1;
        if (next < 0 || next >= songs.size()) return;
        Song ns = songs.get(next);
        if (ns == null || "wav".equalsIgnoreCase(ns.format)) return;
        final String cache = cacheName(ns.path);
        if (new File(cache).exists()) return;
        final String key = ns.path;
        if (key.equals(ioPreloading)) return;
        ioPreloading = key;
        ioScheduler.execute(() -> {
            try {
                new File(CACHE_DIR).mkdirs();
                Process p = new ProcessBuilder(PYTHON, TRANSCODER, "--in", key, "--out", cache, "--ffmpeg", FFMPEG)
                        .redirectErrorStream(true).start();
                byte[] buf = new byte[4096];
                try (java.io.InputStream is = p.getInputStream()) { while (is.read(buf) >= 0) { } }
                p.waitFor();
            } catch (Exception ignored) {
            } finally {
                ioPreloading = null;
            }
        });
    }

    private void doPendingSeek() {
        if (pendingSeekMs > 0) {
            AudioEngine.seek(pendingSeekMs);
            statusLabel.setText("已恢复至 " + fmt(pendingSeekMs) + " 处");
            pendingSeekMs = -1;
        }
    }

    private void next() {
        debugLog(">>> next() 被调用, currentIndex=" + currentIndex);
        ktvFinishPending = false;   /* 手动切歌立即解除收尾等待 */
        if (ktvAutoNext != null) ktvAutoNext.stop();
        if (songs.isEmpty()) return;
        int idx;
        if (playMode == PlayMode.SHUFFLE && songs.size() > 1) {
            idx = rand.nextInt(songs.size());
            while (idx == currentIndex) idx = rand.nextInt(songs.size());
        } else {
            idx = (currentIndex + 1) % songs.size();
        }
        playAt(idx);
    }

    private void prev() {
        if (songs.isEmpty()) return;
        int idx = (currentIndex - 1 + songs.size()) % songs.size();
        playAt(idx);
    }

    /* ---- 播放模式 ---- */
    private void cycleMode() {
        playMode = PlayMode.values()[(playMode.ordinal() + 1) % PlayMode.values().length];
        modeBtn.setText(modeLabel());
        statusLabel.setText("播放模式：" + modeName());
        saveState();
    }

    private String modeLabel() {
        switch (playMode) {
            case REPEAT_ONE: return "单曲循环";
            case SHUFFLE:    return "随机播放";
            default:         return "列表循环";
        }
    }

    private String modeName() {
        switch (playMode) {
            case REPEAT_ONE: return "单曲循环";
            case SHUFFLE:    return "随机播放";
            default:         return "列表循环";
        }
    }

    /** 自动切歌（一首放完时按模式决定下一首） */
    private void autoAdvance() {
        if (songs.isEmpty()) return;
        if (playMode == PlayMode.REPEAT_ONE) {
            playAt(currentIndex);          /* 单曲重播 */
        } else if (djMixOn) {
            playAt(pickDjNext());          /* 4.3：自动串烧按 BPM 接歌 */
        } else {
            next();                        /* 顺序 / 随机走 next() */
        }
    }

    /* ---------- 工具 ---------- */
    private static String cacheName(String path) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(path.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return CACHE_DIR + "\\" + sb + ".wav";
        } catch (Exception e) {
            return CACHE_DIR + "\\" + Math.abs(path.hashCode()) + ".wav";
        }
    }

    private static String fmt(long ms) {
        long sec = ms / 1000;
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    /** 读分离进程的输出，把 vocal_split.py 打的 progress JSON 一行行刷到状态栏 */
    private void drainWithProgress(Process p) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                final String prog = extractProgress(line);
                if (prog != null) SwingUtilities.invokeLater(() -> statusLabel.setText(prog));
            }
        } catch (Exception ignored) {}
    }

    /** 排空进程输出（混音等只关心退出码的命令，避免子进程写满管道阻塞） */
    private void drainQuiet(Process p) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            while (br.readLine() != null) { /* 排空 */ }
        } catch (Exception ignored) {}
    }
    private static String extractProgress(String line) {
        if (line == null || line.isEmpty()) return null;
        try {
            int i = line.indexOf("\"progress\"");
            if (i < 0) return null;
            int c = line.indexOf(':', i);
            int q1 = line.indexOf('"', c);
            int q2 = line.indexOf('"', q1 + 1);
            if (q1 > 0 && q2 > q1) return line.substring(q1 + 1, q2);
        } catch (Exception ignored) {}
        return null;
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        return sb.toString();
    }

    /* ---------- 音质识别（读文件头判断：HiFi / SQ / HQ / 标准） ---------- */
    /** 看一首歌的音质档位：无损=HiFi，mp3 按帧头码率分 HQ/SQ/标准，AAC/OGG 高码率默认 SQ */
    private static String detectQuality(Song s) {
        String fmt = s.format.toLowerCase();
        if (fmt.equals("flac") || fmt.equals("ape") || fmt.equals("wav")) return "HiFi";
        if (fmt.equals("mp3")) {
            int kbps = mp3BitrateKbps(s.path);
            if (kbps >= 320) return "HQ";
            if (kbps >= 224) return "SQ";
            return "标准";
        }
        if (fmt.equals("m4a") || fmt.equals("aac") || fmt.equals("ogg")) return "SQ";
        return "标准";
    }

    /** 读 MP3 第一帧的 bitrate（kbps）；跳过 ID3v2（封面可能几十 KB，按标签大小跳），读不出返回 0 */
    private static int mp3BitrateKbps(String path) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(path, "r")) {
            byte[] h = new byte[10];
            if (raf.read(h) < 10) return 0;
            int off = 0;
            if (h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
                off = 10 + (((h[6] & 0x7F) << 21) | ((h[7] & 0x7F) << 14) | ((h[8] & 0x7F) << 7) | (h[9] & 0x7F));
            }
            /* ID3 标签后跟 4KB 音频数据足够找第一个帧头；标签过小时保证 32KB 缓冲（减小 IO 占用） */
            long want = Math.max(off + 4096L, 32L * 1024);
            int len = (int) Math.min(want, raf.length());
            if (len <= off + 3) return 0;
            byte[] buf = new byte[len];
            raf.seek(0);
            raf.readFully(buf);
            for (int i = off; i + 3 < buf.length; i++) {
                if ((buf[i] & 0xFF) == 0xFF && (buf[i + 1] & 0xE0) == 0xE0) {
                    int b2 = buf[i + 1] & 0xFF;
                    int version = (b2 >> 3) & 0x3;   /* 3=MPEG1，其他=MPEG2/2.5 */
                    int layer = (b2 >> 1) & 0x3;     /* 1=Layer III */
                    int bi = (buf[i + 2] >> 4) & 0xF;
                    if (layer == 1 && bi > 0 && bi < 15) {
                        if (version == 3) {
                            int[] t = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320};
                            return t[bi];
                        } else {
                            int[] t = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
                            return t[bi];
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /* 后台批量识别全部歌曲音质（读文件头很快，识别完刷新表格）。
     * 低优先级 + 分批让路：避免跟播放线程抢磁盘 IO 导致音频一卡一卡。 */
    private void detectAllQualityAsync() {
        final List<Song> snap = new ArrayList<>(songs);
        Thread t = new Thread(() -> {
            int done = 0;
            for (Song s : snap) {
                if (s.quality == null) s.quality = detectQuality(s);
                if (++done % 80 == 0) {
                    try { Thread.sleep(60); } catch (InterruptedException ignored) {}
                }
            }
            SwingUtilities.invokeLater(() -> {
                if (songTableModel != null) songTableModel.fireTableDataChanged();
            });
        }, "quality-detect");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    /* 恢复用户拖好的歌曲列表列宽（config.properties song_cols，重启保留布局） */
    private void applySavedColumnWidths() {
        try {
            File cf = new File(CONFIG);
            if (!cf.exists() || songTable == null) return;
            java.util.Properties p = new java.util.Properties();
            try (InputStream in = new FileInputStream(cf)) { p.load(in); }
            String cols = p.getProperty("song_cols", "");
            String[] parts = cols.split(",");
            for (int i = 0; i < parts.length && i < songTable.getColumnModel().getColumnCount(); i++) {
                int w = Integer.parseInt(parts[i].trim());
                if (w > 20 && w < 3000) songTable.getColumnModel().getColumn(i).setPreferredWidth(w);
            }
        } catch (Exception ignored) {}
    }

    /* ==================== BPM/调性 全库批量检测（打开列表就自动逐首分析，不用点开歌才显示） ====================
     * 结果自动保存：① music_meta.json（重启不丢，列表立即显示）② MySQL song_meta 表（db.properties，连不上自动降级）。
     * 低优先级线程 + 与切歌检测共用 bpmDetecting 防并发（一次只跑一个 python 进程）。 */
    private volatile boolean batchBpmRunning = false;
    private void startBatchBpmDetect() {
        if (batchBpmRunning || songs.isEmpty()) return;
        batchBpmRunning = true;
        Thread t = new Thread(() -> {
            int detected = 0;
            try {
                List<Song> snap = new ArrayList<>(songs);
                int total = snap.size(), done = 0;
                for (Song s : snap) {
                    if (s == null) { done++; continue; }
                    boolean has;
                    synchronized (bpmCache) { has = bpmCache.containsKey(s.path); }
                    if (has) { done++; continue; }          /* 已识别过直接跳过 */
                    while (bpmDetecting) {                  /* 切歌检测正在跑，让路等待 */
                        try { Thread.sleep(400); } catch (InterruptedException ignored) { return; }
                    }
                    bpmDetecting = true;
                    try {
                        Process p = new ProcessBuilder(PYTHON, BPM_DETECTOR, "--in", s.path, "--ffmpeg", FFMPEG)
                                .redirectErrorStream(true).start();
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line);
                        }
                        p.waitFor();
                        double bpm = parseBpm(sb.toString());
                        String key = parseKey(sb.toString());
                        boolean changed = false;
                        if (bpm > 0) { synchronized (bpmCache) { bpmCache.put(s.path, bpm); } changed = true; }
                        if (key != null) { synchronized (keyCache) { keyCache.put(s.path, key); } changed = true; }
                        if (changed) {
                            saveMetaCache();
                            saveMetaToDb(s.path, bpm, key);   /* 自动写入 MySQL（连不上静默降级） */
                            detected++;
                        }
                    } catch (Exception ignored) {
                    } finally {
                        bpmDetecting = false;
                    }
                    done++;
                    final int d = done, t2 = total, dt = detected;
                    SwingUtilities.invokeLater(() -> {
                        if (songTableModel != null) songTableModel.fireTableDataChanged();   /* 检测完立即刷新该行 BPM/调性 */
                        statusLabel.setText("后台分析 BPM/调性 " + d + "/" + t2 + "（已识别 " + dt + " 首）…");
                    });
                }
                final int dtAll = detected;
                SwingUtilities.invokeLater(() ->
                        statusLabel.setText("BPM/调性分析完成：" + total + " 首，本次新识别 " + dtAll + " 首"));
            } finally {
                batchBpmRunning = false;
            }
        }, "bpm-batch");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    /* BPM/调性写入本地 SQLite 的 song_meta 表（4.1 起不再依赖 MySQL / db.properties）；失败静默降级不影响播放 */
    private static void saveMetaToDb(String path, double bpm, String key) {
        try {
            MusicPlayerDB.saveMeta(path, bpm, key);
        } catch (Exception ignored) {}
    }

    /* ---------- 极简 JSON 解析（playlist.json 为固定结构） ---------- */
    private static List<Song> parseSongs(File f) throws IOException {
        List<Song> list = new ArrayList<>();
        try (java.io.Reader r = new java.io.InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
            if (!root.has("songs")) return list;
            com.google.gson.JsonArray arr = root.getAsJsonArray("songs");
            for (com.google.gson.JsonElement el : arr) {
                com.google.gson.JsonObject o = el.getAsJsonObject();
                Song s = new Song();
                s.path = (o.has("path") && !o.get("path").isJsonNull()) ? o.get("path").getAsString() : "";
                s.title = cleanUuName((o.has("title") && !o.get("title").isJsonNull()) ? o.get("title").getAsString() : "");
                s.artist = cleanUuName((o.has("artist") && !o.get("artist").isJsonNull()) ? o.get("artist").getAsString() : "");
                s.format = (o.has("format") && !o.get("format").isJsonNull()) ? o.get("format").getAsString() : "";
                s.duration = (o.has("duration") && !o.get("duration").isJsonNull()) ? o.get("duration").getAsDouble() : 0;
                if (!s.path.isEmpty()) list.add(s);
            }
        }
        return list;
    }

    /* ---------- 数据与渲染 ---------- */
    /* ---- 翻唱录音棚数据/窗口：StudioWork 作品条目 + StudioDialog 录音棚窗口 ---- */
    static class StudioWork {
        String title = "";     /* 歌曲显示名 */
        double score = 0;      /* 演唱总分 0-100 */
        String time = "";      /* 演唱时间 */
        String file = "";      /* 文件路径（演唱录音=麦克风干声；作品=人声+伴奏混音） */
        int type = 0;          /* 0=演唱录音 1=导出作品 */
        String typeLabel() { return type == 1 ? "作品" : "演唱"; }
        String scoreLabel() { return score > 0 ? String.format("%.0f", score) + "分" : "—"; }
    }

    /** 翻唱录音棚窗口：白底黑字 + 聆境绿高亮（跟用户定版风格一致） */
    class StudioDialog extends JDialog {
        private final JLabel statusL = new JLabel(" ", SwingConstants.CENTER);
        private final JLabel curL = new JLabel(" ", SwingConstants.CENTER);
        private final JLabel scoreL = new JLabel("总分：—", SwingConstants.CENTER);
        private final javax.swing.table.DefaultTableModel model = new javax.swing.table.DefaultTableModel(
                new Object[]{"歌名", "评分", "时间", "类型"}, 0) {
            public boolean isCellEditable(int r, int c) { return false; }
        };
        private final JTable table = new JTable(model);
        private final RoundedButton startBtn = new RoundedButton("开始演唱", new Color(0x18, 0xB8, 0x7E));
        private final RoundedButton playBtn = new RoundedButton("回放", new Color(0x18, 0xB8, 0x7E));
        private final RoundedButton exportBtn = new RoundedButton("导出作品", new Color(0x18, 0xB8, 0x7E));
        private final RoundedButton mp3Btn = new RoundedButton("导出 MP3", new Color(0x18, 0xB8, 0x7E));
        private final RoundedButton delBtn = new RoundedButton("删除", new Color(0xE0, 0x5C, 0x5C));
        private final Color BG = new Color(0xFA, 0xFA, 0xFA);
        private final Color FG = new Color(0x20, 0x28, 0x38);
        private final Color ACC = new Color(0x18, 0xB8, 0x7E);

        StudioDialog(JFrame owner) {
            super(owner, "翻唱录音棚", false);
            setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
            JPanel root = new JPanel(new BorderLayout(0, 6));
            root.setBackground(BG);
            root.setBorder(javax.swing.BorderFactory.createEmptyBorder(12, 14, 10, 14));
            JLabel title = new JLabel("翻唱录音棚", SwingConstants.CENTER);
            title.setFont(new Font("Microsoft YaHei", Font.BOLD, 20));
            title.setForeground(ACC);
            root.add(title, BorderLayout.NORTH);
            JPanel mid = new JPanel(new BorderLayout(0, 8));
            mid.setBackground(BG);
            JPanel top = new JPanel(new BorderLayout(0, 4));
            top.setBackground(BG);
            curL.setFont(new Font("Microsoft YaHei", Font.BOLD, 14));
            curL.setForeground(FG);
            statusL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            statusL.setForeground(FG);
            scoreL.setFont(new Font("Microsoft YaHei", Font.BOLD, 22));
            scoreL.setForeground(ACC);
            top.add(curL, BorderLayout.NORTH);
            top.add(statusL, BorderLayout.CENTER);
            top.add(scoreL, BorderLayout.SOUTH);
            mid.add(top, BorderLayout.NORTH);
            JPanel btns = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 2));
            btns.setBackground(BG);
            for (RoundedButton b : new RoundedButton[]{startBtn, playBtn, exportBtn, mp3Btn, delBtn}) {
                b.setMargin(new Insets(4, 12, 4, 12));
                b.setPreferredSize(new Dimension(96, 30));
                b.setForeground(Color.WHITE);
                btns.add(b);
            }
            startBtn.addActionListener(e -> startSing());
            playBtn.addActionListener(e -> playRec());
            exportBtn.addActionListener(e -> exportWork());
            mp3Btn.addActionListener(e -> exportSelectedMp3());
            delBtn.addActionListener(e -> deleteSelected());
            mid.add(btns, BorderLayout.CENTER);
            table.setFillsViewportHeight(true);
            table.setRowHeight(26);
            table.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            table.getTableHeader().setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
            table.getTableHeader().setForeground(FG);
            table.setBackground(Color.WHITE);
            table.setForeground(FG);
            table.setSelectionBackground(new Color(0xDD, 0xF3, 0xE9));
            table.getColumnModel().getColumn(0).setPreferredWidth(240);
            table.getColumnModel().getColumn(1).setPreferredWidth(70);
            table.getColumnModel().getColumn(2).setPreferredWidth(130);
            table.getColumnModel().getColumn(3).setPreferredWidth(60);
            table.addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (e.getClickCount() == 2) { int r = table.getSelectedRow();
                        if (r >= 0) playWork(studioWorks.get(r)); }
                }
            });
            JScrollPane worksScroll = new JScrollPane(table);
            attachFastWheel(worksScroll);
            mid.add(worksScroll, BorderLayout.SOUTH);
            root.add(mid, BorderLayout.CENTER);
            RoundedButton closeBtn = new RoundedButton("关闭", new Color(0x88, 0x93, 0xA3));
            closeBtn.setMargin(new Insets(4, 16, 4, 16));
            closeBtn.setForeground(Color.WHITE);
            closeBtn.addActionListener(e -> setVisible(false));
            JPanel bottom = new JPanel(new FlowLayout(FlowLayout.CENTER));
            bottom.setBackground(BG);
            bottom.add(closeBtn);
            root.add(bottom, BorderLayout.SOUTH);
            setContentPane(root);
            setSize(560, 560);
            setLocationRelativeTo(owner);
        }

        /** 窗口显示时刷新当前歌与列表 */
        void refreshCurrent() {
            Song s = currentSongOrNull();
            curL.setText("当前歌曲：" + (s != null ? s.display() : "（未选择）"));
            if (s == null) statusL.setText("请先在歌库选中一首歌");
            else statusL.setText(ktvActive ? "正在演唱中，唱完自动出分…" : "就绪：点「开始演唱」跟着伴奏唱，唱完自动评分存作品");
            scoreL.setText(ktvActive ? "演唱中…" : "总分：—");
        }

        void refreshWorks() {
            model.setRowCount(0);
            for (StudioWork w : studioWorks)
                model.addRow(new Object[]{w.title, w.scoreLabel(), w.time, w.typeLabel()});
        }

        /** 唱完收分（finishKtv 钩子）：更新总分 + 自动登记演唱录音 */
        void onFinish(double pct) {
            scoreL.setText("总分：" + String.format("%.0f", pct) + "（" + KtvEngine.grade(pct) + "）");
            Song s = currentSongOrNull();
            if (ktvRecFile != null && ktvRecFile.exists() && s != null) {
                StudioWork w = new StudioWork();
                w.title = s.display(); w.score = pct;
                w.time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date());
                w.file = ktvRecFile.getAbsolutePath(); w.type = 0;
                studioWorks.add(0, w);
                saveStudioWorks();
                refreshWorks();
            }
            statusL.setText("唱完啦！总分 " + String.format("%.0f", pct) + "。可回放我的声音 / 导出作品，或点「开始演唱」再唱一遍");
        }

        /** 开始演唱：确保当前歌在播 → 开 KTV 录音评分（复用大播放页 KTV 引擎） */
        void startSing() {
            Song s = currentSongOrNull();
            if (s == null) { statusL.setText("请先在歌库选中一首歌再进录音棚"); return; }
            try {
                int idx = songs.indexOf(s);
                if (idx >= 0 && (!s.path.equals(currentPlayingPath))) {
                    playAt(idx);
                    statusL.setText("正在播放《" + s.display() + "》…");
                }
                openKtvWindow(s);
                statusL.setText("正在分析原唱旋律…参考就绪后跟着伴奏唱，唱完自动出分存作品");
                scoreL.setText("演唱中…");
            } catch (Exception ex) {
                statusL.setText("启动失败：" + ex.getMessage());
            }
        }

        /** 回放：最近一次演唱录音（麦克风干声） */
        void playRec() {
            if (ktvRecFile == null || !ktvRecFile.exists()) { statusL.setText("还没有演唱录音，唱完一遍再回放"); return; }
            if (AudioEngine.AVAILABLE) AudioEngine.play(ktvRecFile.getAbsolutePath());
            statusL.setText("正在回放我的演唱…");
        }

        /** 导出作品：人声+伴奏混音 WAV 到 mix\作品，并登记列表 */
        void exportWork() {
            if (ktvRecFile == null || !ktvRecFile.exists()) { statusL.setText("还没有演唱录音，唱完一遍再导出"); return; }
            File before = null;
            Song s = currentSongOrNull();
            if (s != null) before = new File(MIX_DIR + "\\作品\\" + safeFileName(s.display()) + "_作品.wav");
            exportKtvWork();
            File after = (before != null && before.exists()) ? before : null;
            if (after == null) {
                /* 导出弹窗改了 ktvStatusL，从作品目录找最新文件兜底 */
                File dir = new File(MIX_DIR + "\\作品");
                if (dir.exists()) {
                    File[] fs = dir.listFiles((d, n) -> n.endsWith(".wav"));
                    if (fs != null && fs.length > 0) {
                        File newest = fs[0];
                        for (File f : fs) if (f.lastModified() > newest.lastModified()) newest = f;
                        after = newest;
                    }
                }
            }
            if (after != null && after.exists()) {
                StudioWork w = new StudioWork();
                w.title = (s != null ? s.display() : "演唱作品");
                w.score = 0; w.time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date());
                w.file = after.getAbsolutePath(); w.type = 1;
                studioWorks.add(0, w);
                saveStudioWorks();
                refreshWorks();
                statusL.setText("作品已导出：" + after.getName());
            } else {
                statusL.setText("导出失败：没有伴奏缓存（先分离人声再唱再导出）");
            }
        }

        /** 导出选中作品的 MP3（ffmpeg 转码到作品目录） */
        void exportSelectedMp3() {
            int r = table.getSelectedRow();
            if (r < 0) { statusL.setText("先在列表选中一个作品再导出 MP3"); return; }
            StudioWork w = studioWorks.get(r);
            File src = new File(w.file);
            if (!src.exists()) { statusL.setText("文件不存在（可能已被移动）"); return; }
            try {
                File dir = new File(MIX_DIR + "\\作品\\MP3");
                if (!dir.exists()) dir.mkdirs();
                String base = safeFileName(w.title);
                File out = new File(dir, base + (w.type == 1 ? "_作品" : "_演唱") + ".mp3");
                Process p = new ProcessBuilder(FFMPEG, "-y", "-i", src.getAbsolutePath(), "-b:a", "320k", out.getAbsolutePath())
                        .redirectErrorStream(true).start();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    while (br.readLine() != null) {}
                }
                p.waitFor();
                if (out.exists() && out.length() > 0) statusL.setText("MP3 已导出：" + out.getAbsolutePath());
                else statusL.setText("MP3 导出失败（ffmpeg 转码出错）");
            } catch (Exception ex) {
                statusL.setText("MP3 导出失败：" + ex.getMessage());
            }
        }

        /** 删除选中作品（仅从列表移除，不动文件，防误删） */
        void deleteSelected() {
            int r = table.getSelectedRow();
            if (r < 0) { statusL.setText("先在列表选中一个作品再删除"); return; }
            studioWorks.remove(r);
            saveStudioWorks();
            refreshWorks();
            statusL.setText("已从列表移除（文件保留在磁盘）");
        }

        /** 播放列表里的某个作品/演唱 */
        void playWork(StudioWork w) {
            File f = new File(w.file);
            if (!f.exists()) { statusL.setText("文件不存在"); return; }
            if (AudioEngine.AVAILABLE) AudioEngine.play(w.file);
            statusL.setText("正在播放：" + w.title + "（" + w.typeLabel() + "）");
        }
    }

    static class Song {
        String path = "", title = "", artist = "", format = "";
        double duration;
        String quality;                      /* 音质档位：HiFi / SQ / HQ / 标准（读取文件头识别，后台填充） */
        String aiSrcPath = null;             /* 2.1 功能⑤：AI 换声版指向的原曲路径（A/B 试听用） */
        private String pyTitleCache, pyArtistCache;   /* 拼音首字母缓存 */

        String display() {
            String t = title.isEmpty() ? path : title;
            if (!artist.isEmpty()) t = artist + " - " + t;
            if (duration > 0) t += "  (" + fmt((long) (duration * 1000)) + ")";
            return t;
        }

        /** 列表用：不含时长 */
        String displayShort() {
            String t = title.isEmpty() ? path : title;
            if (!artist.isEmpty()) t = artist + " - " + t;
            return t;
        }

        /** 歌名拼音首字母（"红颜如霜"→"hyrs"，英文原样小写），用于中英混搜 */
        String pinyinTitle() {
            if (pyTitleCache == null) pyTitleCache = PinyinUtil.key(title);
            return pyTitleCache;
        }

        /** 歌手拼音首字母 */
        String pinyinArtist() {
            if (pyArtistCache == null) pyArtistCache = PinyinUtil.key(artist);
            return pyArtistCache;
        }
    }

    /* 拼音首字母工具：基于 GB2312 一级汉字区位区间（3755 字按拼音排序），
     * 无第三方依赖、离线可用；多音字取区位表默认读音（搜索场景够用）。 */
    static class PinyinUtil {
        /* 区间表：[起始码, 结束码, 首字母]（GB2312 一级汉字拼音排序区间） */
        private static final int[][] ZONES = {
            {0xB0A1, 0xB0C4, 'A'}, {0xB0C5, 0xB2C0, 'B'}, {0xB2C1, 0xB4ED, 'C'},
            {0xB4EE, 0xB6E9, 'D'}, {0xB6EA, 0xB7A1, 'E'}, {0xB7A2, 0xB8C0, 'F'},
            {0xB8C1, 0xB9FD, 'G'}, {0xB9FE, 0xBBF6, 'H'}, {0xBBF7, 0xBFA5, 'J'},
            {0xBFA6, 0xC0AB, 'K'}, {0xC0AC, 0xC2E7, 'L'}, {0xC2E8, 0xC4C2, 'M'},
            {0xC4C3, 0xC5B5, 'N'}, {0xC5B6, 0xC5BD, 'O'}, {0xC5BE, 0xC6D9, 'P'},
            {0xC6DA, 0xC8BA, 'Q'}, {0xC8BB, 0xC8F5, 'R'}, {0xC8F6, 0xCBF9, 'S'},
            {0xCBFA, 0xCDD9, 'T'}, {0xCDDA, 0xCEF3, 'W'}, {0xCEF4, 0xD188, 'X'},
            {0xD189, 0xD4D0, 'Y'}, {0xD4D1, 0xD7F9, 'Z'}
        };

        /* 错位字修正表：经典区间表对少量字归区有误（「雪」在 0xD1A9 被归 Y 实读 xue），
         * 加上常见多音字按歌名语境取常用读音；搜拼音首字母时以修正为准。 */
        private static final java.util.Map<Character, Character> OVERRIDES = new java.util.HashMap<>();
        static {
            OVERRIDES.put('学', 'x'); OVERRIDES.put('旬', 'x'); OVERRIDES.put('曾', 'c');
            OVERRIDES.put('泊', 'p'); OVERRIDES.put('薛', 'x'); OVERRIDES.put('血', 'x');
            OVERRIDES.put('迅', 'x'); OVERRIDES.put('长', 'z'); OVERRIDES.put('雪', 'x');
        }

        /** 单个字符 → 首字母；非汉字原样小写返回 */
        static char initial(char c) {
            Character ov = OVERRIDES.get(c);
            if (ov != null) return ov;
            if (c < 128) return Character.toLowerCase(c);
            try {
                byte[] gb = String.valueOf(c).getBytes("GB2312");
                if (gb.length != 2) return 0;
                int code = ((gb[0] & 0xFF) << 8) | (gb[1] & 0xFF);
                for (int[] z : ZONES) {
                    if (code >= z[0] && code <= z[1]) return (char) z[2];
                }
            } catch (Exception ignored) {}
            return 0;
        }

        /** 字符串 → 拼音首字母序列（"红颜如霜"→"hyrs"，英文保留小写），统一小写便于搜索匹配 */
        static String key(String s) {
            if (s == null || s.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                char k = initial(c);
                if (k != 0) sb.append(k);
            }
            return sb.toString().toLowerCase();
        }
    }

    static class LrcLine {
        long timeMs;
        String text;
        LrcLine(long t, String x) { timeMs = t; text = x; }
        public String toString() { return text; }
    }

    /** 歌曲表格模型（对齐 MORIN：序号 / 歌曲 / 歌手 / 专辑 / 时长；专辑用格式替代展示） */
    /** X1 迷你播放器进度条：自绘轨道 + 已播高亮 + 圆点；点击/拖动跳转播放位置 */
    class MiniProgressBar extends JComponent {
        private double ratio = 0;      /* 0~1 */
        private long durMs = 0;
        private boolean scrubbing = false;

        MiniProgressBar() {
            setOpaque(false);
            addMouseListener(new MouseAdapter() {
                public void mousePressed(MouseEvent e) { miniDraggingBar = true; scrubbing = true; seekTo(e); }
                public void mouseReleased(MouseEvent e) { scrubbing = false; miniDraggingBar = false; }
            });
            addMouseMotionListener(new MouseMotionAdapter() {
                public void mouseDragged(MouseEvent e) { if (scrubbing) seekTo(e); }
            });
        }

        void setProgress(long pos, long dur) {
            durMs = dur;
            ratio = dur > 0 ? Math.max(0.0, Math.min(1.0, (double) pos / dur)) : 0;
            repaint();
        }

        private void seekTo(MouseEvent e) {
            if (!AudioEngine.AVAILABLE) return;
            long dur = AudioEngine.getDuration();
            if (dur <= 0) return;
            double r = Math.max(0.0, Math.min(1.0, (e.getX() - 2) / (double) Math.max(1, getWidth() - 4)));
            AudioEngine.seek((long) (dur * r));
            setProgress(AudioEngine.getPosition(), dur);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int trackY = h / 2 - 2;
            g2.setColor(Theme.col(0xE4E8EE, 0x2A323E));
            g2.fillRoundRect(2, trackY, w - 4, 4, 4, 4);
            if (durMs > 0 && ratio > 0) {
                int pw = Math.max(8, (int) ((w - 4) * ratio));
                g2.setColor(C_ACCENT);
                g2.fillRoundRect(2, trackY, pw, 4, 4, 4);
                g2.fillOval(2 + pw - 5, trackY - 3, 10, 10);
            }
            g2.dispose();
        }
    }

    /* ---- X1：迷你窗位置/尺寸持久化（mini_player.json，屏幕外自动修正） ---- */

    /** X3 听歌报告：BPM 分布柱状图（慢速/中速/快速三区间，自绘） */
    class ReportBarPanel extends JPanel {
        private int[] vals = new int[3];
        private final String[] LABELS = { "慢速 <90", "中速 90-120", "快速 >120" };

        ReportBarPanel() {
            setOpaque(true);
            setBackground(C_PANEL2);
            setBorder(BorderFactory.createLineBorder(C_BORDER));
            setPreferredSize(new Dimension(0, 150));
        }
        void setData(int[] v) { vals = v == null ? new int[3] : v; repaint(); }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int baseY = h - 36;
            int maxVal = Math.max(1, Math.max(vals[0], Math.max(vals[1], vals[2])));
            int bw = Math.min(54, w / 9);
            int total = vals[0] + vals[1] + vals[2];
            if (total == 0) {
                g2.setColor(C_SUB);
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
                g2.drawString("暂无 BPM 数据（歌曲尚未识别 BPM）", 16, h / 2);
                g2.dispose();
                return;
            }
            for (int i = 0; i < 3; i++) {
                int bh = (int) ((double) vals[i] / maxVal * (baseY - 28));
                int x = (w - 3 * bw - 2 * 34) / 2 + i * (bw + 34);
                g2.setColor(Color.decode(CHART_COLORS[i % CHART_COLORS.length]));
                g2.fillRoundRect(x, baseY - bh, bw, bh, 6, 6);
                g2.setColor(C_TEXT);
                g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
                String n = String.valueOf(vals[i]);
                int tw = g2.getFontMetrics().stringWidth(n);
                g2.drawString(n, x + bw / 2 - tw / 2, baseY - bh - 6);
                g2.setColor(C_SUB);
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
                String lb = LABELS[i];
                int lw = g2.getFontMetrics().stringWidth(lb);
                g2.drawString(lb, x + bw / 2 - lw / 2, baseY + 16);
            }
            g2.dispose();
        }
    }

    /** X3 听歌报告：常听歌手饼图（扇形 + 右侧图例，自绘） */
    class ReportPiePanel extends JPanel {
        private List<Object[]> data = new ArrayList<>();
        private long total = 0;

        ReportPiePanel() {
            setOpaque(true);
            setBackground(C_PANEL2);
            setBorder(BorderFactory.createLineBorder(C_BORDER));
            setPreferredSize(new Dimension(0, 170));
        }
        void setData(List<Object[]> artists, long plays) {
            data = artists == null ? new ArrayList<Object[]>() : new ArrayList<>(artists);
            total = plays;
            repaint();
        }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int h = getHeight();
            if (data.isEmpty() || total <= 0) {
                g2.setColor(C_SUB);
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
                g2.drawString("暂无歌手数据", 16, h / 2);
                g2.dispose();
                return;
            }
            double cx = 104, cy = h / 2, rad = Math.min(60, h / 2 - 16);
            double start = 0;
            int ci = 0;
            for (Object[] a : data) {
                double cnt = ((Number) a[1]).doubleValue();
                double sweep = cnt / total * 360.0;
                if (sweep > 0.5) {
                    g2.setColor(Color.decode(CHART_COLORS[ci % CHART_COLORS.length]));
                    g2.fill(new java.awt.geom.Arc2D.Double(cx - rad, cy - rad, rad * 2, rad * 2,
                            start - 90, sweep, java.awt.geom.Arc2D.PIE));
                }
                start += sweep;
                ci++;
            }
            g2.setColor(C_BORDER);
            g2.drawOval((int) (cx - rad), (int) (cy - rad), (int) (rad * 2), (int) (rad * 2));
            /* 图例 */
            int ly = 26;
            g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            for (int i = 0; i < data.size() && i < 8; i++) {
                Object[] a = data.get(i);
                long cnt = ((Number) a[1]).longValue();
                double pct = total > 0 ? cnt * 100.0 / total : 0;
                g2.setColor(Color.decode(CHART_COLORS[i % CHART_COLORS.length]));
                g2.fillRoundRect(214, ly - 10, 10, 10, 3, 3);
                g2.setColor(C_TEXT);
                String line = (String) a[0] + " · " + cnt + " 次 · " + String.format(java.util.Locale.ROOT, "%.1f", pct) + "%";
                g2.drawString(line, 232, ly);
                ly += 18;
            }
            g2.dispose();
        }
    }

    private java.awt.Rectangle loadMiniPlayerState() {
        try {
            File f = new File(MINI_FILE);
            if (!f.exists()) return null;
            String json = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            return new java.awt.Rectangle(o.get("x").getAsInt(), o.get("y").getAsInt(),
                    o.get("w").getAsInt(), o.get("h").getAsInt());
        } catch (Exception e) { return null; }
    }

    private void saveMiniPlayerState() {
        if (miniWin == null) return;
        try {
            java.awt.Rectangle r = miniWin.getBounds();
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("x", r.x); o.addProperty("y", r.y);
            o.addProperty("w", r.width); o.addProperty("h", r.height);
            java.nio.file.Files.write(new File(MINI_FILE).toPath(),
                    o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    static class SongTableModel extends javax.swing.table.AbstractTableModel {
        private ListModel<Song> src;
        private final String[] cols = {"", "歌曲", "歌手", "格式", "音质", "时长", "BPM", "调性", "码率"};
        private final java.util.Map<String, Double> bpmRef;
        private final java.util.Map<String, String> keyRef;
        private final java.util.Set<String> checkedRef;   /* X4：批量勾选（引用主类 Set） */

        SongTableModel(ListModel<Song> source, java.util.Map<String, Double> bpmRef,
                       java.util.Map<String, String> keyRef, java.util.Set<String> checkedRef) {
            this.src = source; this.bpmRef = bpmRef; this.keyRef = keyRef; this.checkedRef = checkedRef;
        }

        void setSource(ListModel<Song> s) { src = s; fireTableDataChanged(); }

        Song songAt(int row) {
            if (src == null || row < 0 || row >= src.getSize()) return null;
            return src.getElementAt(row);
        }

        int indexOf(Song s) {
            if (src == null) return -1;
            for (int i = 0; i < src.getSize(); i++) {
                if (src.getElementAt(i) == s) return i;
            }
            return -1;
        }

        public int getRowCount() { return src == null ? 0 : src.getSize(); }
        public int getColumnCount() { return cols.length; }
        public String getColumnName(int c) { return cols[c]; }

        public Object getValueAt(int r, int c) {
            Song s = songAt(r);
            if (s == null) return "";
            switch (c) {
                case 0: return checkedRef.contains(s.path) ? "☑" : "☐";   /* X4：批量勾选列 */
                case 1: return s.title.isEmpty() ? s.path : s.title;
                case 2: return s.artist;
                case 3: return s.format;
                case 4: return s.quality == null ? "…" : s.quality;
                case 5: return s.duration > 0 ? fmt((long) (s.duration * 1000)) : "--:--";
                case 6: { Double b = bpmRef.get(s.path); return (b == null || b <= 0) ? "—" : String.valueOf(Math.round(b)); }
                case 7: { String k = keyRef.get(s.path); return k == null ? "—" : k; }
                case 8: { String b = bitrateCache.get(s.path); return b == null ? "…" : b; }   /* 码率列（自动爬取，后台探测） */
            }
            return "";
        }
    }

    /** 歌曲表格渲染器：当前播放行蓝底蓝字，其余白底深字；序号列居中灰字 */
    class SongTableRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            Song s = (table.getModel() instanceof SongTableModel)
                    ? ((SongTableModel) table.getModel()).songAt(row) : null;
            boolean playing = (s != null && !songs.isEmpty() && currentIndex >= 0
                    && currentIndex < songs.size() && s == songs.get(currentIndex));
            setOpaque(true);
            if (playing) {
                setBackground(C_SELECT);
                setForeground(C_ACCENT);
                setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
            } else if (isSelected) {
                setBackground(C_SELECT);
                setForeground(C_ACCENT);
                setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
            } else if (row == hoverRow) {
                /* 悬停行：浅绿背景 + 深色文字（无选中时也有定位感） */
                setBackground(C_HOVER);
                setForeground(column == 0 ? C_SUB : (Theme.isDark() ? new Color(0xECECEC) : C_TEXT));
                setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
            } else {
                /* 4.1.4：默认行透明，露出壁纸背景（文字颜色不变，保证可读） */
                setOpaque(false);
                setBackground(new Color(0,0,0,0));
                setForeground(column == 0 ? C_SUB : (Theme.isDark() ? new Color(0xF0F0F0) : C_TEXT));
                setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
            }
            if (column == 0) setHorizontalAlignment(SwingConstants.CENTER);
            else setHorizontalAlignment(SwingConstants.LEFT);
            setBorder(new EmptyBorder(0, column == 0 ? 0 : 8, 0, 8));
            /* 第 0 列：播放中 ▶（Segoe UI Symbol 有字形）/ 勾选 ☑☐ / 空 */
            if (column == 0) {
                if (playing) {
                    setFont(new Font("Segoe UI Symbol", Font.BOLD, 12));
                    setText("▶");
                    return this;
                }
                Song sc = (table.getModel() instanceof SongTableModel)
                        ? ((SongTableModel) table.getModel()).songAt(row) : null;
                boolean chk = sc != null && checkedPaths.contains(sc.path);
                setText(chk ? "☑" : "☐");
                setFont(new Font("Segoe UI Symbol", Font.BOLD, 14));
                setForeground(chk ? C_ACCENT : C_SUB);
                return this;
            }
            /* 码率列着色（选中/播放行保持主题色；深色模式提亮）：未知灰、已知淡蓝 */
            if (column == 8 && !playing && !isSelected) {
                String br = bitrateCache.get(s == null ? "" : s.path);
                if (br == null || "—".equals(br)) { setForeground(C_SUB); if (br == null) setText("…"); }
                else setForeground(Theme.isDark() ? new Color(0x9CCCF0) : new Color(0x6F, 0xB8, 0xE8));
            }
            /* 音质列按档位着色（当前播放/选中行保持主题色；深色模式提亮） */
            if (column == 4 && !playing && !isSelected) {
                String q = (s == null) ? null : s.quality;
                if ("HiFi".equals(q)) setForeground(Theme.isDark() ? new Color(0x66C28A) : new Color(0x2E, 0x7D, 0x32));   /* 绿：无损 */
                else if ("SQ".equals(q)) setForeground(Theme.isDark() ? new Color(0x6BB5E8) : new Color(0x1E, 0x6F, 0xC2)); /* 蓝：超清 */
                else if ("HQ".equals(q)) setForeground(Theme.isDark() ? new Color(0xF0A84D) : new Color(0xE6, 0x8A, 0x00)); /* 橙：高品质 */
                else setForeground(C_SUB);                                            /* 灰：标准 */
            }
            return this;
        }
    }

    /** 右侧歌词自绘组件：固定行高 + 当前行绿色居中 + 缓动平滑滚动（无 JList 闪烁） */
    class SideLrcPanel extends JComponent {
        private static final int LINE_H = 44;   /* 双行高度：歌词 + 小字翻译 */
        private final java.util.List<LrcLine> lines = new java.util.ArrayList<>();
        private final java.util.List<String> trans = new java.util.ArrayList<>();
        private final Font plain = new Font("Microsoft YaHei", Font.PLAIN, 13);
        private final Font bold = new Font("Microsoft YaHei", Font.BOLD, 14);
        private final Font transFont = new Font("Microsoft YaHei", Font.PLAIN, 11);   /* 翻译小字 */
        private volatile int curIdx = -1;
        private double scrollY = 0, targetY = 0;
        private final javax.swing.Timer anim = new javax.swing.Timer(16, e -> step());

        SideLrcPanel() {
            setOpaque(true);
            setBackground(C_PANEL);
            setPreferredSize(new Dimension(320, 0));
        }

        void setLines(java.util.List<LrcLine> ls) {
            lines.clear();
            if (ls != null) lines.addAll(ls);
            trans.clear();
            for (int i = 0; i < lines.size(); i++) trans.add("");
            curIdx = -1;
            scrollY = targetY = 0;
            anim.stop();
            repaint();
        }

        /** 同步翻译行（与歌词行等长，不足补空）：翻译字体比歌词小 */
        void setTrans(java.util.List<String> tr) {
            trans.clear();
            if (tr != null) {
                for (int i = 0; i < tr.size(); i++) trans.add(tr.get(i) == null ? "" : tr.get(i));
            }
            while (trans.size() < lines.size()) trans.add("");
            repaint();
        }

        void setCurIdx(int idx) {
            curIdx = idx;
            if (idx >= 0 && idx < lines.size()) {
                targetY = idx * LINE_H - (getHeight() - LINE_H) / 2.0;   /* 当前行滚到垂直居中 */
                if (!anim.isRunning()) anim.start();   /* 平滑滚动动画 */
            }
            repaint();
        }

        private void step() {
            double diff = targetY - scrollY;
            if (Math.abs(diff) < 0.5) { scrollY = targetY; anim.stop(); }
            else {
                /* 缓动 + 每帧最大 6px：跟手不平滑到发虚，也不跳 */
                double stepLen = Math.max(-6.0, Math.min(6.0, diff * 0.15));
                scrollY += stepLen;
            }
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(C_PANEL);
            g2.fillRect(0, 0, getWidth(), getHeight());
            int midY = (getHeight() - LINE_H) / 2;   /* 当前行基线位置 */
            if (lines.isEmpty()) {
                g2.setFont(plain);
                g2.setColor(C_SUB);
                String t = "暂无歌词";
                int w = g2.getFontMetrics().stringWidth(t);
                g2.drawString(t, (getWidth() - w) / 2, getHeight() / 2 + 6);
                g2.dispose();
                return;
            }
            int first = Math.max(0, (int) Math.floor((scrollY - LINE_H) / LINE_H));
            boolean greenPainted = false;
            int greenY = -1;
            for (int i = first; i < lines.size(); i++) {
                double y = i * LINE_H - scrollY;
                if (y > getHeight() + LINE_H) break;
                if (i == curIdx) {
                    g2.setFont(bold);
                    g2.setColor(C_ACCENT);
                    greenPainted = true;
                    greenY = (int) y;
                } else {
                    g2.setFont(plain);
                    double dist = Math.abs(i * LINE_H - scrollY - midY) / (LINE_H * 2.6);
                    int a = Math.max(80, (int) (255 * (1 - Math.min(1.0, dist))));
                    g2.setColor(Theme.dark ? new Color(0xB4, 0xB4, 0xBA, a) : new Color(0x6B, 0x72, 0x7A, a));
                }
                /* 歌词行（行内偏上） */
                String t = lines.get(i).text;
                if (t.isEmpty()) t = "·";
                int w = g2.getFontMetrics().stringWidth(t);
                int ty = (int) (y + (LINE_H + g2.getFontMetrics().getAscent() - g2.getFontMetrics().getDescent()) / 2 - 9);
                g2.drawString(t, Math.max(6, (getWidth() - w) / 2), ty);
                /* 翻译行（歌词下方，字体更小）：与歌词同步滚动 */
                String tt = (i < trans.size()) ? trans.get(i) : "";
                if (!tt.isEmpty()) {
                    g2.setFont(transFont);
                    g2.setColor(i == curIdx
                            ? Theme.col(0x2E8C5F, 0x3ED695)
                            : Theme.col(0x9AA0A8, 0x8A8A90));
                    int tw = g2.getFontMetrics().stringWidth(tt);
                    g2.drawString(tt, Math.max(6, (getWidth() - tw) / 2), (int) y + LINE_H - 5);
                }
            }
            /* 渲染探针（1 秒节流）：确认绿行到底画没画、画在哪 */
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastPaintLog > 1000) {
                lastPaintLog = nowMs;
                lrcLog("paint curIdx=" + curIdx + " lines=" + lines.size() + " green=" + greenPainted
                        + " greenY=" + greenY + " scrollY=" + (int) scrollY + " H=" + getHeight()
                        + " first=" + first + " vis=" + (int) ((getHeight() + LINE_H) / LINE_H));
            }
            g2.dispose();
        }
    }

    static class LyricOverlay {
        private final JFrame win;
        private final LrcScroller scroller;
        private final JMenuItem lockItem;
        private final JPopupMenu popup;
        private boolean on = false;
        private boolean locked = false;
        private Point dragOffset;
        private int fontSize = 26;   /* 桌面歌词字号，大点醒目（QQ音乐那种） */
        private java.util.List<LrcLine> lines = new java.util.ArrayList<>();

        LyricOverlay() {
            win = new JFrame();
            win.setUndecorated(true);
            win.setAlwaysOnTop(true);
            try {
                win.setBackground(new Color(0, 0, 0, 0));   /* 完全透明 */
            } catch (Exception ignored) {
                win.setBackground(new Color(0x0E, 0x12, 0x1E));
            }
            win.setLayout(new BorderLayout());

            scroller = new LrcScroller();
            win.add(scroller, BorderLayout.CENTER);
            win.setSize(700, 66);
            Dimension sd = Toolkit.getDefaultToolkit().getScreenSize();
            win.setLocation((sd.width - win.getWidth()) / 2, sd.height - win.getHeight() - 120);
            win.setFocusableWindowState(false);

            MouseAdapter ma = new MouseAdapter() {
                public void mousePressed(MouseEvent e) {
                    if (!locked) dragOffset = e.getPoint();
                    if (e.isPopupTrigger()) showMenu(e);
                }
                public void mouseDragged(MouseEvent e) {
                    if (locked || dragOffset == null) return;
                    Point p = e.getLocationOnScreen();
                    win.setLocation(p.x - dragOffset.x, p.y - dragOffset.y);
                }
                public void mouseReleased(MouseEvent e) {
                    dragOffset = null;
                    if (e.isPopupTrigger()) showMenu(e);
                }
            };
            scroller.addMouseListener(ma);
            scroller.addMouseMotionListener(ma);
            scroller.setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));

            lockItem = new JMenuItem("锁定歌词（固定位置）");
            lockItem.addActionListener(e -> setLocked(!locked));
            JMenuItem smaller = new JMenuItem("字号缩小");
            smaller.addActionListener(e -> changeFont(-2));
            JMenuItem bigger = new JMenuItem("字号放大");
            bigger.addActionListener(e -> changeFont(2));
            JMenuItem close = new JMenuItem("关闭桌面歌词");
            close.addActionListener(e -> hideOverlay());
            popup = new JPopupMenu();
            popup.add(lockItem);
            popup.addSeparator();
            popup.add(smaller);
            popup.add(bigger);
            popup.addSeparator();
            popup.add(close);
        }

        void showOverlay() { on = true; win.setVisible(true); }
        void hideOverlay() { on = false; win.setVisible(false); }
        void toggle() { if (on) hideOverlay(); else showOverlay(); }
        boolean isOn() { return on; }
        boolean isLocked() { return locked; }
        Point getLocation() { return win.getLocation(); }
        void moveTo(int x, int y) { win.setLocation(x, y); }

        void setLines(java.util.List<LrcLine> l) {
            lines = (l == null ? new java.util.ArrayList<LrcLine>() : l);
            scroller.clearCache();
            scroller.repaint();
        }

        /** 连续滚动 + 逐字进度：idx=当前行，lineP=行内 0~1，chars=已唱字数（-1 未开始，>=len 整行亮） */
        void update(int idx, double lineP, double chars) {
            scroller.update(idx, lineP, chars);
        }

        void setLocked(boolean l) {
            locked = l;
            scroller.setCursor(l ? Cursor.getDefaultCursor()
                    : Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
            lockItem.setText(l ? "解除锁定" : "锁定歌词（固定位置）");
            if (l) dragOffset = null;
        }

        private void changeFont(int delta) {
            fontSize = Math.max(12, Math.min(30, fontSize + delta));
            scroller.clearCache();
            scroller.repaint();
        }

        /** 长句自动缩小字号（窗口宽 700，预留 30px 边距），保证最后一个字完整显示 */
        private int fitSize(String t) {
            if (t == null) return fontSize;
            int size = fontSize;
            while (size > 12 && t.length() * size > 660) size -= 2;
            return size;
        }

        /* 桌面歌词字体：微软雅黑加粗（跟大播放页歌词同款，笔画粗更清晰）
         * 10-06 修复：外部加载的「得意黑」在播放器进程内对个别汉字渲染异常，如「没」显示成「ご」；
         * 系统字体渲染稳定，隔离测试验证正常；颜色逻辑不受影响（这次只动字重不动颜色）。 */
        private static final java.util.Map<Integer, Font> FONT_CACHE = new java.util.HashMap<>();
        static Font roundFont(int size) {
            Font cached = FONT_CACHE.get(size);
            if (cached != null) return cached;
            Font f = new Font("Microsoft YaHei", Font.BOLD, size);
            FONT_CACHE.put(size, f);
            return f;
        }

        private void showMenu(MouseEvent e) {
            lockItem.setText(locked ? "解除锁定" : "锁定歌词（固定位置）");
            popup.show(scroller, e.getX(), e.getY());
        }

        /* 桌面歌词滚动：当前句居中，上一句滑走、下一句滑进来，逐字高亮（QQ音乐内味）
         * 性能：每行歌词提前渲染成白字图和灰字图两张缓存，滚动直接贴图；
         * 逐字高亮用 clip 裁宽度平滑推（像素级连续，不一顿一顿），每帧就画 1~2 次。 */
        class LrcScroller extends JComponent {
            private int idx = 0;
            private double lineP = 0;
            private double kChars = -1;
            private double dispOff = 0;          /* 显示偏移：切句后快速衰减到 0（居中） */
            private long lineAnimStart = 0;       /* 切句动画开始时间（按时间插值，匀速不卡） */
            private final java.util.Map<String, RowRender> rowCache = new java.util.HashMap<>();
            private int cacheFontSize = -1;

            /** 一行歌词的渲染缓存 */
            class RowRender {
                BufferedImage white, gray;
                int[] prefixW;          /* prefixW[i] = 前 i 个字的像素宽度 */
                int imgW, imgH;
            }

            void update(int i, double p, double c) {
                double rh = fontSize * 2.0;
                boolean newLine = (i != idx);
                if (newLine) {
                    dispOff = rh;               /* 新句从下方匀速滑入 */
                    lineAnimStart = System.currentTimeMillis();  /* 记录动画开始时间 */
                }
                /* 先存旧值再赋新值，不然变化检测不触发，逐字高亮不刷新 */
                boolean chgChars = (c != kChars);
                boolean chgLineP = (Math.abs(p - lineP) > 1e-4);
                idx = Math.max(0, Math.min(Math.max(0, lines.size() - 1), i));
                lineP = p;
                kChars = c;
                boolean changed = newLine || chgChars || chgLineP;
                if (dispOff > 0.5) {
                    /* 按实际时间插值：280ms 完成，不管帧率怎么波动都匀速（QQ音乐式丝滑） */
                    long elapsed = System.currentTimeMillis() - lineAnimStart;
                    double t = Math.min(1.0, elapsed / 280.0);
                    /* easeOut 缓动：开头快结尾慢，更自然 */
                    double ease = 1.0 - (1.0 - t) * (1.0 - t);
                    dispOff = rh * (1.0 - ease);
                    if (t >= 1.0) dispOff = 0;
                    changed = true;
                }
                if (changed) repaint();
            }

            void clearCache() { rowCache.clear(); cacheFontSize = -1; }

            private RowRender cachedRow(String t, int size) {
                if (cacheFontSize != size) { rowCache.clear(); cacheFontSize = size; }
                /* 缓存上限：最多保留 30 行歌词的图（约 12MB），防长时间使用内存无限增长 */
                if (rowCache.size() >= 30) rowCache.clear();
                RowRender rr = rowCache.get(t);
                if (rr != null) return rr;
                Font f = roundFont(size);
                FontMetrics fm = getFontMetrics(f);
                int pad = 3;
                int w = fm.stringWidth(t) + pad * 2;
                int h = fm.getHeight() + pad * 2;
                rr = new RowRender();
                rr.imgW = w;
                rr.imgH = h;
                rr.white = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
                rr.gray = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
                Graphics2D iw = rr.white.createGraphics();
                iw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                iw.setFont(f);
                iw.setColor(new Color(0x14, 0x38, 0x8A));   /* 深蓝投影（立体感） */
                iw.drawString(t, pad + 1, pad + fm.getAscent() + 2);
                iw.setPaint(new java.awt.LinearGradientPaint(0f, 0f, 0f, (float) h,
                        new float[] {0f, 0.4f, 1f},
                        new Color[] {new Color(0x4F, 0xC3, 0xF7), new Color(0x4F, 0xC3, 0xF7),
                                new Color(0xFF, 0xD5, 0x4F)}));   /* 天蓝(顶部40%不动) → 渐变 → 亮黄（QQ音乐同款） */
                drawStroke(iw, t, pad, pad + fm.getAscent(), null);
                iw.dispose();
                Graphics2D ig = rr.gray.createGraphics();
                ig.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                ig.setFont(f);
                drawStroke(ig, t, pad, pad + fm.getAscent(), dimColor);
                ig.dispose();
                rr.prefixW = new int[t.length() + 1];
                for (int i = 0; i < t.length(); i++) {
                    rr.prefixW[i + 1] = rr.prefixW[i] + fm.stringWidth(t.substring(i, i + 1));
                }
                rowCache.put(t, rr);
                return rr;
            }

            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                        RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                if (w < 40 || h < 20) { g2.dispose(); return; }
                if (lines.isEmpty()) {
                    g2.setFont(roundFont(fontSize));
                    FontMetrics fm = g2.getFontMetrics();
                    String msg = "♪ 暂无歌词";
                    int x = (w - fm.stringWidth(msg)) / 2;
                    int y = h / 2 - fm.getHeight() / 2 + fm.getAscent();
                    drawStroke(g2, msg, x, y, dimColor);
                    g2.dispose();
                    return;
                }
                int n = lines.size();
                if (idx < 0) idx = 0;
                if (idx >= n) idx = n - 1;
                int cy = h / 2;
                /* QQ音乐式水平滚动：当前唱的字永远在屏幕中间，歌词整体左右滑动 */
                drawRowHScroll(g2, idx, cy);
                g2.dispose();
            }

            private void drawRow(Graphics2D g2, int i, int cy, double centerOff, boolean isCur) {
                if (i < 0 || i >= lines.size()) return;
                String t = lines.get(i).text;
                if (t == null || t.isEmpty()) return;
                int size = fitSize(t);
                int y = (int) Math.round(cy + centerOff);
                RowRender rr = cachedRow(t, size);
                int x = (getWidth() - rr.imgW) / 2;
                int top = y - rr.imgH / 2;
                if (!isCur) {
                    g2.drawImage(rr.gray, x, top, null);
                    return;
                }
                double k = kChars;
                if (k < 0 || k >= t.length()) {
                    g2.drawImage(k >= t.length() ? rr.white : rr.gray, x, top, null);
                    return;
                }
                /* 平滑逐字 + 水浸式高亮：核心全白，边界 3 段逐级淡出（75%→50%→25%），
                 * 像水浸过文字一样柔和化开，没有硬切边。 */
                int brightN = (int) Math.floor(k);
                double frac = k - brightN;
                int pad = 3;
                double brightW = pad + rr.prefixW[brightN]
                        + frac * (rr.prefixW[brightN + 1] - rr.prefixW[brightN]);
                g2.drawImage(rr.gray, x, top, null);
                if (brightW > 0) {
                    int bw = (int) Math.ceil(brightW);
                    Shape old = g2.getClip();
                    g2.clipRect(x, top, bw, rr.imgH);
                    g2.drawImage(rr.white, x, top, null);
                    g2.setClip(old);
                    /* 边界水浸渐晕：白字以逐级透明度覆盖在灰字上，形成柔和过渡 */
                    int fade = Math.min(21, rr.imgW - bw);
                    if (fade > 4) {
                        java.awt.Composite orig = g2.getComposite();
                        int segs = 3, segW = fade / segs;
                        for (int s = 0; s < segs; s++) {
                            int fx = bw - fade + s * segW;
                            g2.setComposite(java.awt.AlphaComposite.SrcOver
                                    .derive(1f - (s + 1) / (float) (segs + 1)));
                            g2.clipRect(x + fx, top, segW, rr.imgH);
                            g2.drawImage(rr.white, x, top, null);
                            g2.setClip(old);
                        }
                        g2.setComposite(orig);
                    }
                }
            }

            /** QQ音乐式水平滚动：当前字居中，歌词整体左右滑动，已唱白/未唱灰 */
            private void drawRowHScroll(Graphics2D g2, int i, int cy) {
                if (i < 0 || i >= lines.size()) return;
                String t = lines.get(i).text;
                if (t == null || t.isEmpty()) return;
                int size = fitSize(t);
                int y = (int) Math.round(cy);
                RowRender rr = cachedRow(t, size);
                int top = y - rr.imgH / 2;
                int w = getWidth();

                double k = kChars;
                /* 计算当前唱到的字在整行里的像素中心位置 */
                double curX;
                if (k < 0) {
                    /* 还没开始唱：整句居中 */
                    curX = rr.imgW / 2.0;
                } else if (k >= t.length()) {
                    /* 唱完了：整句靠右（最后一个字在中间） */
                    curX = rr.imgW - 2;
                } else {
                    int brightN = (int) Math.floor(k);
                    double frac = k - brightN;
                    double charStart = rr.prefixW[brightN];
                    double charEnd = rr.prefixW[brightN + 1];
                    curX = charStart + frac * (charEnd - charStart);
                }

                /* 歌词整体偏移：让当前字在屏幕中间 */
                int offsetX = (int) Math.round(w / 2.0 - curX);

                /* 边界限制：歌词左边缘不超过屏幕左边+20，右边缘不超过屏幕右边-20 */
                int minX = -rr.imgW + w - 20;
                int maxX = 20;
                if (offsetX < minX) offsetX = minX;
                if (offsetX > maxX) offsetX = maxX;

                /* 画灰色底图（未唱部分） */
                g2.drawImage(rr.gray, offsetX, top, null);

                /* 已唱部分画白色（从最左边到当前字位置） */
                if (k > 0) {
                    int brightEndX = (int) Math.ceil(curX);
                    int bw = brightEndX - offsetX;
                    if (bw > 0) {
                        Shape old = g2.getClip();
                        g2.clipRect(offsetX, top, bw, rr.imgH);
                        g2.drawImage(rr.white, offsetX, top, null);
                        g2.setClip(old);
                    }
                }
            }
        }

        /* 未唱行颜色：半透明白（QQ 音乐未唱行风格：黑底上淡白可见，不抢当前句） */
        private static final Color dimColor = new Color(255, 255, 255, 150);

        /** 按 t 插值颜色：t=1 偏 c1，t=0 偏 c2 */
        private static Color blend(Color c1, Color c2, float t) {
            return new Color(
                    (int) (c1.getRed() * t + c2.getRed() * (1 - t)),
                    (int) (c1.getGreen() * t + c2.getGreen() * (1 - t)),
                    (int) (c1.getBlue() * t + c2.getBlue() * (1 - t)));
        }

        /* 16 方向圆环描边后画主体文字；color 为 null 时用进入时的 Paint（渐变）。
         * 注意：描边 setColor 会覆盖 Paint，画主体前必须恢复，否则渐变/彩色全变黑字。 */
        private static void drawStroke(Graphics2D g2, String s, int x, int y, Color color) {
            if (s == null || s.isEmpty()) return;
            double r = 3.0;
            java.awt.Paint keep = g2.getPaint();   /* 记住渐变等 Paint，描边后恢复 */
            g2.setColor(Color.BLACK);
            for (int i = 0; i < 8; i++) {   /* 8 方向 45° 间隔，肉眼无差、绘制开销减半 */
                int ox = (int) Math.round(r * Math.cos(i * Math.PI / 4));
                int oy = (int) Math.round(r * Math.sin(i * Math.PI / 4));
                if (ox != 0 || oy != 0) g2.drawString(s, x + ox, y + oy);
            }
            g2.setPaint(keep);
            if (color != null) g2.setColor(color);
            g2.drawString(s, x, y);
        }
    }

    /** 渐变歌词标签：竖向蓝→黄渐变 + 深蓝投影（QQ 音乐式立体感），用于沉浸式大播放页当前句 */
    static class GradientLabel extends JLabel {
        private final Color c1, cMid, c2;
        GradientLabel(String text, int size, Color c1, Color cMid, Color c2) {
            super(text, SwingConstants.CENTER);
            this.c1 = c1; this.cMid = cMid; this.c2 = c2;
            setFont(new Font("Microsoft YaHei", Font.BOLD, size));
            setOpaque(false);
        }
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            String t = getText();
            if (t == null || t.isEmpty()) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setFont(getFont());
            FontMetrics fm = g2.getFontMetrics();
            int x = Math.max(0, (getWidth() - fm.stringWidth(t)) / 2);
            int asc = fm.getAscent(), desc = fm.getDescent();
            int baseline = Math.max(asc, (getHeight() - (asc + desc)) / 2 + asc);
            g2.setColor(new Color(0x10, 0x2A, 0x66, 170));   /* 深蓝投影 */
            g2.drawString(t, x + 2, baseline + 3);
            g2.setPaint(new java.awt.LinearGradientPaint(0f, baseline - asc, 0f, baseline + desc,
                    new float[] {0f, 0.55f, 1f},
                    new Color[] {c1, cMid, c2}));   /* 蓝(55%) → 深蓝 → 金黄 */
            g2.drawString(t, x, baseline);
            g2.dispose();
        }
    }

    /** 大播放页滚动歌词：桌面歌词同款平滑滚动（当前句居中大字逐字渐变 + 远近透明度），KTV 逐句评分 */
    static class NpScrollLrc extends JPanel {
        private static final int LINE_H = 104;   /* 当前句行高：KTV 大歌词 60px + 评分/翻译 */
        private static final int LINE_SMALL = 78;  /* 歌词行距：22px 灰字 + 呼吸空间 */
        private static final int LINE_NEXT = 150;  /* 下一句起始偏移：避开当前句下方评分(121)/翻译(149)区 */
        private final java.util.List<LrcLine> lines = new java.util.ArrayList<>();
        private final java.util.List<String> trans = new java.util.ArrayList<>();
        private volatile int curIdx = -1;
        private double scrollY = 0, targetY = 0;
        private double chars = -1;        /* 当前句已唱字数 */
        private String lineScore = "";    /* KTV：本句评分文本 */
        private boolean ktvOn = false;
        private final javax.swing.Timer anim = new javax.swing.Timer(16, e -> step());
        private final Color c1 = new Color(0x2E, 0x8B, 0xFF), cMid = new Color(0x1E, 0x5F, 0xD0), c2 = new Color(0xFF, 0xC9, 0x40);

        NpScrollLrc() {
            setOpaque(false);
            setPreferredSize(new Dimension(0, 340));
            setMinimumSize(new Dimension(0, 250));   /* 保底高度：防止 GridBag 空间不足被压扁 */
        }

        /** 同步歌词 + 翻译（翻译字体比歌词小） */
        void setLines(java.util.List<LrcLine> ls, java.util.List<String> tr) {
            lines.clear();
            if (ls != null) lines.addAll(ls);
            trans.clear();
            if (tr != null) { for (String x : tr) trans.add(x == null ? "" : x); }
            while (trans.size() < lines.size()) trans.add("");
            curIdx = -1; scrollY = targetY = 0;
            anim.stop();
            repaint();
        }

        /** 播放进度驱动：idx 当前句 / chars 逐字进度 / score 本句分 / ktv 是否 KTV */
        void update(int idx, double ch, String score, boolean ktv) {
            chars = ch;
            lineScore = score == null ? "" : score;
            ktvOn = ktv;
            if (idx != curIdx) {
                curIdx = idx;
                if (idx >= 0 && idx < lines.size()) {
                    targetY = idx * LINE_H - (getHeight() - LINE_H) / 2.0;   /* 当前句滚到垂直居中 */
                    if (!anim.isRunning()) anim.start();
                }
            }
            repaint();
        }

        private void step() {
            double diff = targetY - scrollY;
            if (Math.abs(diff) < 0.5) { scrollY = targetY; anim.stop(); }
            else {
                double s = Math.max(-13.0, Math.min(13.0, diff * 0.16));   /* 缓动 + 每帧限速：跟手不跳 */
                scrollY += s;
            }
            repaint();
        }

        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (lines.isEmpty()) {
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 15));
                g2.setColor(new Color(0x6E, 0x77, 0x8C));
                String t = ktvOn ? "歌词加载中或暂无歌词，评分照常进行…" : "暂无歌词（下载同名 .lrc 歌词文件后自动显示）";
                int tw = g2.getFontMetrics().stringWidth(t);
                g2.drawString(t, Math.max(0, (w - tw) / 2), h / 2);
                g2.dispose();
                return;
            }
            int midY = (h - LINE_H) / 2;
            int curBase = (curIdx >= 0 && curIdx < lines.size()) ? (int) (curIdx * LINE_H - scrollY) : 0;
            /* 当前句之前的句：紧凑行距，一屏多显示几行 */
            for (int i = (curIdx >= 0 ? curIdx : 0) - 1; i >= 0; i--) {
                double y = curBase - (curIdx - i) * LINE_SMALL;
                if (y < -LINE_SMALL - 30) break;
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 22));
                double dist = Math.abs(y - midY) / (LINE_H * 2.4);
                int a = Math.max(70, (int) (255 * (1 - Math.min(1.0, dist))));
                g2.setColor(new Color(0x9A, 0xA6, 0xBC, a));
                String t = lines.get(i).text;
                if (t.isEmpty()) t = "·";
                int tw = g2.getFontMetrics().stringWidth(t);
                g2.drawString(t, Math.max(0, (w - tw) / 2),
                        (int) y + (LINE_SMALL + g2.getFontMetrics().getAscent() - g2.getFontMetrics().getDescent()) / 2);
            }
            if (curIdx >= 0 && curIdx < lines.size()) {
                /* 当前句：KTV 超大字号居中，逐字渐变高亮 */
                double y = curBase;
                g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 60));
                String t = lines.get(curIdx).text;
                if (t.isEmpty()) t = "·";
                FontMetrics fm = g2.getFontMetrics();
                int textW = fm.stringWidth(t);
                int x = Math.max(0, (w - textW) / 2);
                int asc = fm.getAscent(), desc = fm.getDescent();
                int baseline = (int) y + (LINE_H + asc - desc) / 2;
                int lit = (chars < 0) ? 0 : (chars >= t.length() ? t.length() : (int) chars);
                if (lit < t.length()) {
                    String rest = t.substring(lit);
                    g2.setColor(new Color(0xC9, 0xD6, 0xE8, 90));
                    g2.drawString(rest, x + fm.stringWidth(t.substring(0, lit)), baseline);
                }
                if (lit > 0) {
                    String done = t.substring(0, lit);
                    g2.setPaint(new java.awt.LinearGradientPaint(0f, baseline - asc, 0f, baseline + desc,
                            new float[]{0f, 0.55f, 1f}, new Color[]{c1, cMid, c2}));
                    g2.drawString(done, x, baseline);
                }
                /* KTV：本句评分（唱到哪句给哪句的分） */
                if (ktvOn && !lineScore.isEmpty()) {
                    g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 18));
                    g2.setColor(new Color(0xFF, 0xD1, 0x66));
                    String s = lineScore;
                    int sw = g2.getFontMetrics().stringWidth(s);
                    g2.drawString(s, Math.max(0, (w - sw) / 2), baseline + 44);
                }
                /* 翻译小字（当前句下方，字体比歌词小） */
                if (curIdx < trans.size() && !trans.get(curIdx).isEmpty()) {
                    g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 16));
                    g2.setColor(new Color(0x9A, 0xC8, 0xFF, 210));
                    String tt = trans.get(curIdx);
                    int tw = g2.getFontMetrics().stringWidth(tt);
                    g2.drawString(tt, Math.max(0, (w - tw) / 2), baseline + 72);
                }
            }
            /* 当前句之后的句：下一句避开评分/翻译区，再往后恢复常规行距 */
            for (int i = curIdx + 1; i < lines.size(); i++) {
                double off = LINE_NEXT + Math.max(0, i - curIdx - 1) * LINE_SMALL;
                double y = curBase + off;
                if (y > h + LINE_SMALL) break;
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 22));
                double dist = Math.abs(y - midY) / (LINE_H * 2.4);
                int a = Math.max(70, (int) (255 * (1 - Math.min(1.0, dist))));
                g2.setColor(new Color(0x9A, 0xA6, 0xBC, a));
                String t = lines.get(i).text;
                if (t.isEmpty()) t = "·";
                int tw = g2.getFontMetrics().stringWidth(t);
                g2.drawString(t, Math.max(0, (w - tw) / 2),
                        (int) y + (LINE_SMALL + g2.getFontMetrics().getAscent() - g2.getFontMetrics().getDescent()) / 2);
            }
            g2.dispose();
        }
    }

    /** KTV 音高律动条：KTV 机风格——一排竖长方形柱，随演唱音高上下跳动（音准决定颜色），参考音高横线 */
    static class KtvJumpBar extends JPanel {
        private static final double LO = Math.log(65.0), HI = Math.log(1200.0);   /* 音域 65Hz~1200Hz（对数） */
        private static final int BARS = 26;
        private final double[] barH = new double[BARS];
        private final float[] spec = new float[BARS];   /* 实时频谱：柱子像频谱一样随音乐跳动 */
        private double refHz = -1, userHz = -1;
        private double pct = 0;
        private double lastBase = 0.1, volF = 0;   /* 音高基准 + 音量强度（驱动波浪动画） */
        private long animTick = 0;
        private final javax.swing.Timer anim = new javax.swing.Timer(16, e -> step());

        KtvJumpBar() {
            setOpaque(false);
            setPreferredSize(new Dimension(0, 84));
            setMinimumSize(new Dimension(0, 84));
            setMaximumSize(new Dimension(Short.MAX_VALUE, 84));
            for (int i = 0; i < BARS; i++) barH[i] = 0.1;
            anim.start();   /* 常驻动画：柱子持续跳动，不随音高稳定而停 */
        }

        void setPitch(double ref, double user, double p) {
            setPitch(ref, user, p, 0);
        }

        void setPitch(double ref, double user, double p, double vol) {
            refHz = ref; userHz = user; pct = p;
            lastBase = user > 0 ? Math.max(0.05, Math.min(1.0, (Math.log(Math.max(LO, Math.min(HI, user))) - LO) / (HI - LO))) : 0.1;
            volF = vol > 0 ? Math.min(1.0, vol / 28.0) : 0;   /* 音量脉动：唱得响柱子跳得欢 */
        }

        private void step() {
            animTick++;
            /* 拉实时频谱（与正常页频谱同源）：伴奏一起就跳，像频谱一样活起来 */
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                AudioEngine.getSpectrumInto(spec, BARS);
            } else {
                java.util.Arrays.fill(spec, 0f);
            }
            for (int i = 0; i < BARS; i++) {
                float v = spec[i];
                if (v < 0.012f) v = 0f;   /* 底噪抑制，静止时干净 */
                double wave = 0.05 * Math.sin(animTick * 0.15 + i * 0.85) * (0.3 + 0.7 * volF);
                /* 频谱为主 + 音高抬底 + 波浪：伴奏动它就动，唱歌时整体更高 */
                double t = Math.max(0.04, Math.min(1.0, v * (0.65 + 0.35 * volF) + lastBase * 0.18 + wave));
                barH[i] += (t - barH[i]) * 0.28;
            }
            repaint();
        }

        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (w < 40) { g2.dispose(); return; }
            /* 顶部：整曲百分比（大字号、居中、紧贴动条上方） */
            g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 14));
            g2.setColor(pct >= 80 ? new Color(0x5C, 0xE0, 0xB0) : pct >= 60 ? new Color(0xFF, 0xC9, 0x40) : new Color(0xFF, 0x6B, 0x6B));
            String s = String.format("%.0f%%", Math.max(0, Math.min(100, pct)));
            g2.drawString(s, Math.max(0, (w - g2.getFontMetrics().stringWidth(s)) / 2), 18);
            int topY = 24;                       /* 柱子区顶部：给百分比留一行 */
            double usable = h - 30;              /* 柱子区：顶部 24px 文字 + 底部 6px 呼吸 */
            /* 参考音高横线（KTV 音准线） */
            if (refHz > 0) {
                int ry = (int) (topY + usable * (1 - (Math.log(Math.max(LO, Math.min(HI, refHz))) - LO) / (HI - LO)));
                g2.setColor(new Color(0x4D, 0xE8, 0xE8));
                g2.fillRect(0, ry - 2, w, 4);
            }
            /* 一排竖长方形柱：随音高跳动，颜色=音准 */
            Color barColor = new Color(0x5C, 0xE0, 0xB0);
            if (refHz > 0 && userHz > 0) {
                double semis = Math.abs(12.0 * Math.log(userHz / refHz) / Math.log(2.0));
                barColor = semis <= 1.5 ? new Color(0x5C, 0xE0, 0xB0)
                        : semis <= 3.0 ? new Color(0xFF, 0xC9, 0x40) : new Color(0xFF, 0x6B, 0x6B);
            }
            int bw = Math.max(6, (w - 20) / BARS);
            int gap = Math.max(2, bw / 4);
            int totalW = BARS * (bw + gap) - gap;
            int x0 = Math.max(0, (w - totalW) / 2);
            for (int i = 0; i < BARS; i++) {
                int bh = (int) (barH[i] * usable);
                if (bh < 4) bh = 4;
                int x = x0 + i * (bw + gap);
                int y = (int) (topY + usable - bh);
                g2.setColor(barColor);
                g2.fillRoundRect(x, y, bw, bh, 3, 3);
                /* 顶部高光 */
                g2.setColor(new Color(255, 255, 255, 70));
                g2.fillRect(x + 2, y + 1, bw - 4, 2);
            }
            g2.dispose();
        }
    }

    /** 底部中央合成面板：进度条 + 时间 + 彩虹波形律动，一体绘制（像一条会动的进度条） */
    /* 2.0 专业频谱分析器：64 段对数频谱条 + 峰值保持 + 渐变配色 + 网格刻度；
     * KTV 唱歌时叠加实时音高曲线（黄线），频谱本身就是「专业感」可视化的核心。 */
    /** VU 电平表（调音台通道条用）：-40dB 起跳，绿→黄→红，峰值保持衰减 */
    class VUMeter extends JComponent {
        private double level = 0;      /* 当前电平 0..1 */
        private double peakHold = 0;   /* 峰值保持 */
        private long lastDecay = System.currentTimeMillis();

        VUMeter() {
            setOpaque(false);
        }

        void setLevel(double l) {
            level = Math.max(0.0, Math.min(1.0, l));
            if (level > peakHold) peakHold = level;
            long now = System.currentTimeMillis();
            if (now - lastDecay > 350) {
                peakHold = Math.max(0.0, peakHold - 0.12);   /* 峰值缓慢回落 */
                lastDecay = now;
            }
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int barW = Math.max(6, w - 13);   /* 右侧 13px 留给 dB 刻度 */
            /* 表盘背板 */
            g2.setColor(Theme.col(0xE8ECF0, 0x24262B));
            g2.fill(new java.awt.geom.RoundRectangle2D.Double(0, 0, barW - 1, h - 1, 4, 4));
            if (h <= 8) { g2.dispose(); return; }
            int seg = Math.max(2, h / 36);            /* 最小段高 */
            int lit = (int) Math.round(level * 36);   /* 点亮段数（-40dB 起跳近似映射） */
            int padX = 2;
            int bw = Math.max(2, (barW - padX * 2) / 3); /* 分段条宽 */
            for (int k = 0; k < lit; k++) {
                double t = k / 36.0;
                Color c = t < 0.62 ? new Color(0x35, 0xC2, 0x7C)   /* 绿 */
                        : t < 0.85 ? new Color(0xF2, 0xC5, 0x3B)   /* 黄 */
                        : new Color(0xF0, 0x6E, 0x6E);              /* 红 */
                g2.setColor(c);
                int y = h - 2 - (k + 1) * seg;
                g2.fillRect(padX, y, bw, seg - 1);
            }
            /* 峰值保持线 */
            int pkY = h - 2 - (int) Math.round(peakHold * 36) * seg;
            if (pkY > 2 && pkY < h - 3) {
                g2.setColor(new Color(0xFF, 0xFF, 0xFF));
                g2.fillRect(0, pkY, barW, Math.max(1, seg / 2));
            }
            /* dB 刻度（-20 / -10 / 0）：level 1.0≈0dB，0.0≈-40dB */
            double[] marks = {0.5, 0.75, 1.0};
            String[] txt = {"-20", "-10", "0"};
            g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 6));
            for (int m = 0; m < marks.length; m++) {
                int my = h - 2 - (int) Math.round(marks[m] * 36) * seg;
                if (my < 2 || my > h - 3) continue;
                g2.setColor(Theme.col(0xAAB2BB, 0x6A7280));
                g2.drawLine(barW, my, barW + 4, my);
                g2.drawString(txt[m], barW + 5, my + 5);
            }
            g2.dispose();
        }
    }

    class SpectrumPanel extends JPanel {
        static final int BANDS = 64;
        private final float[] buf = new float[BANDS];
        private final float[] peak = new float[BANDS];
        private final javax.swing.Timer t = new javax.swing.Timer(33, e -> { fetch(); repaint(); });

        SpectrumPanel() {
            setOpaque(false);
            setPreferredSize(new Dimension(0, 60));
            setMinimumSize(new Dimension(0, 48));
            t.start();
        }

        private void fetch() {
            if (AudioEngine.AVAILABLE && AudioEngine.getState() == 1) {
                AudioEngine.getSpectrumInto(buf, BANDS);
            } else {
                Arrays.fill(buf, 0f);
            }
            for (int i = 0; i < BANDS; i++) {
                if (buf[i] > peak[i]) peak[i] = buf[i];
                else peak[i] *= 0.94f;
                if (peak[i] < 0.015f) peak[i] = 0f;
                if (buf[i] < 0.012f) buf[i] = 0f;   /* 底噪抑制，静止时干净 */
            }
        }

        /** 频段→渐变配色：低频绿 → 中频青 → 高频蓝 → 紫（与主色调一致的专业感） */
        private Color grad(float t) {
            if (t < 0.34f) {
                float s = t / 0.34f;
                return new Color((int)(0x31 + (0x2E - 0x31) * s), (int)(0xC2 + (0xCC - 0xC2) * s), (int)(0x7C + (0xC4 - 0x7C) * s));
            } else if (t < 0.67f) {
                float s = (t - 0.34f) / 0.33f;
                return new Color((int)(0x2E + (0x4D - 0x2E) * s), (int)(0xCC + (0x8F - 0xCC) * s), (int)(0xC4 + (0xFF - 0xC4) * s));
            } else {
                float s = (t - 0.67f) / 0.33f;
                return new Color((int)(0x4D + (0x9B - 0x4D) * s), (int)(0x8F + (0x59 - 0x8F) * s), (int)(0xFF + (0xB6 - 0xFF) * s));
            }
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (w < 60 || h < 40) { g2.dispose(); return; }

            /* 背景：半透明圆角卡片 */
            g2.setColor(new Color(255, 255, 255, 8));
            g2.fillRoundRect(0, 0, w, h, 14, 14);

            /* 网格刻度线（3 条横线，专业分析仪质感） */
            g2.setColor(new Color(255, 255, 255, 16));
            for (int gy = 1; gy <= 3; gy++) {
                int y = h * gy / 4;
                g2.drawLine(8, y, w - 8, y);
            }

            /* 64 段竖条 + 峰值白点 */
            float bw = (float) w / BANDS;
            float barW = Math.max(2f, bw * 0.55f);
            int baseY = h - 14;
            for (int i = 0; i < BANDS; i++) {
                float v = buf[i];
                if (v < 0.01f && peak[i] < 0.02f) continue;
                int bh = Math.max(3, (int) (v * (h - 22)));
                int x = (int) (i * bw + (bw - barW) / 2);
                g2.setColor(grad(i / (float) BANDS));
                g2.fillRoundRect(x, baseY - bh, (int) barW, bh, 3, 3);
                int ph = Math.max(2, (int) (peak[i] * (h - 22)));
                g2.setColor(new Color(255, 255, 255, 170));
                g2.fillRect(x, baseY - ph - 2, (int) barW, 2);
            }

            /* KTV 唱歌时：实时音高曲线（黄线，跟随演唱旋律起伏） */
            if (ktvMode && ktvPitch > 0) {
                double f = Math.max(80.0, Math.min(1500.0, ktvPitch));
                double logT = (Math.log(f / 80.0)) / (Math.log(1500.0 / 80.0));   /* 对数映射到频段 */
                int x = (int) (logT * w);
                int y = baseY - (int) (0.72 * (h - 22));
                g2.setColor(new Color(0xFF, 0xC9, 0x40, 230));
                g2.setStroke(new BasicStroke(2.5f));
                g2.drawLine(x - 7, y, x + 7, y);
                g2.drawLine(x, y - 7, x, y + 7);
            }
            g2.dispose();
        }
    }

    class ProgressWavePanel extends JPanel {        /** 彩虹色阶（红 → 橙 → 黄 → 绿 → 青 → 蓝 → 紫） */
        private final Color[] RAINBOW = {
                new Color(0xFF, 0x5A, 0x5A), new Color(0xFF, 0xA2, 0x3B),
                new Color(0xFF, 0xE0, 0x66), new Color(0x4C, 0xE0, 0x7E),
                new Color(0x2E, 0xCC, 0xC4), new Color(0x4D, 0x8F, 0xFF),
                new Color(0x9B, 0x59, 0xB6)};
        private final float[] RAINBOW_FRAC = {0f, 0.17f, 0.33f, 0.5f, 0.67f, 0.83f, 1f};

        ProgressWavePanel() {
            setOpaque(false);
            setPreferredSize(new Dimension(0, 46));
            MouseAdapter ma = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) { dragSeek(e); draggingProgress = true; }
                @Override
                public void mouseDragged(MouseEvent e) { dragSeek(e); }
                @Override
                public void mouseReleased(MouseEvent e) {
                    draggingProgress = false;
                    commitSeek();
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        /** 根据鼠标 x 更新进度显示（拖动中） */
        private void dragSeek(MouseEvent e) {
            if (!AudioEngine.AVAILABLE || AudioEngine.getState() != 1) return;
            int w = getWidth();
            if (w < 40) return;
            int tw = w - 150;                     /* 4.0.1 进度条缩短：与绘制对齐 */
            int x = Math.max(0, Math.min(tw, e.getX() - 2));
            progressValue = (int) (x * 1000L / tw);
            repaint();
        }

        private void commitSeek() {
            if (!AudioEngine.AVAILABLE || AudioEngine.getState() != 1) return;
            long dur = AudioEngine.getDuration();
            if (dur > 0) {
                AudioEngine.seek(progressValue * dur / 1000L);
            }
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (w < 40 || h < 20) { g2.dispose(); return; }
            boolean playing = AudioEngine.AVAILABLE && AudioEngine.getState() == 1;

            /* 4.0.1：进度条缩短 + 时间加大加亮（右侧留 150px，时间清晰可读） */
            int tw = w - 150;
            int trackH = 8, trackY = (h - trackH) / 2;
            g2.setColor(Theme.col(0xE3E7EF, 0x2A313B));
            g2.fillRoundRect(2, trackY, tw, trackH, 4, 4);
            int pv = Math.max(0, Math.min(1000, progressValue));
            if (pv > 0) {
                int fw = (int) (tw * pv / 1000f);
                g2.setPaint(new LinearGradientPaint(0, 0, tw, 0,
                        new float[]{0f, 1f},
                        new Color[]{new Color(0x31, 0xC2, 0x7C), new Color(0x1F, 0xA6, 0x6B)}));
                g2.fillRoundRect(2, trackY, Math.max(8, fw), trackH, 4, 4);
                g2.setColor(Color.WHITE);
                g2.fillOval(2 + fw - 6, trackY - 2, 12, 12);
            }

            long pos = playing ? AudioEngine.getPosition() : 0;
            long dur = playing ? AudioEngine.getDuration() : 0;
            String time = fmt(pos) + " / " + (dur > 0 ? fmt(dur) : "--:--");
            g2.setFont(new Font("Consolas", Font.BOLD, 13));
            FontMetrics fm = g2.getFontMetrics();
            g2.setColor(C_TEXT);
            g2.drawString(time, w - 4 - fm.stringWidth(time), trackY + trackH / 2 + fm.getAscent() / 2 - 1);

            g2.dispose();
        }
    }

    /** 混音台的独奏/静音小按钮：自己画圆角 toggle，不然 Windows 自带样式会把字渲染成"....." */
    static class SMButton extends JToggleButton {
        SMButton(String t) {
            super(t);
            setPreferredSize(new Dimension(30, 24));
            setFocusPainted(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setOpaque(false);
            setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
            setCursor(new Cursor(Cursor.HAND_CURSOR));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            boolean on = isSelected();
            /* 选中：蓝底白字；未选：浅灰底深字 */
            g2.setColor(on ? new Color(0x3D, 0x6F, 0xE8) : Theme.col(0xE9EDF3, 0x2A3244));
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 7, 7);
            g2.setColor(on ? new Color(0x2E, 0x58, 0xC4) : new Color(0xC9, 0xCF, 0xDA));
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 7, 7);
            g2.setColor(on ? Color.WHITE : new Color(0x5A, 0x66, 0x7A));
            g2.setFont(getFont());
            FontMetrics fm = g2.getFontMetrics();
            String txt = getText();
            g2.drawString(txt, (getWidth() - fm.stringWidth(txt)) / 2,
                    (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    /** 专辑封面（圆角，无封面时渐变+音符占位） */    static class CoverPanel extends JPanel {
        private Image cover;

        void setCover(Image img) { cover = img; repaint(); }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setClip(new RoundRectangle2D.Double(0, 0, w - 1, h - 1, 16, 16));
            if (cover != null) {
                int iw = cover.getWidth(null), ih = cover.getHeight(null);
                if (iw > 0 && ih > 0) {
                    g2.setColor(Theme.col(0xECEEF2, 0x18181B)); g2.fillRect(0, 0, w, h);
                    /* 封面铺满容器（cover 模式，居中裁剪）：正方形容器没有灰边，
                     * 横版/竖版图都填满，多余部分裁掉（QQ音乐/网易云同款做法）。 */
                    double scale = Math.max((double) w / iw, (double) h / ih);
                    int dw = (int) (iw * scale), dh = (int) (ih * scale);
                    g2.drawImage(cover, (w - dw) / 2, (h - dh) / 2, dw, dh, null);
                } else {
                    drawPlaceholder(g2, w, h);
                }
            } else {
                drawPlaceholder(g2, w, h);
            }
            g2.setClip(null);
            /* 外发光 + 亮描边 */
            g2.setColor(new Color(0x31, 0xC2, 0x7C, 60));
            g2.drawRoundRect(-2, -2, w + 3, h + 3, 18, 18);
            g2.setColor(C_BORDER);
            g2.drawRoundRect(0, 0, w - 1, h - 1, 16, 16);
            g2.dispose();
        }

        private void drawPlaceholder(Graphics2D g2, int w, int h) {
            /* 柔和蓝紫渐变底（白色简洁适配） */
            g2.setPaint(new GradientPaint(0, 0, Theme.col(0xECEEF2, 0x18181B), w, h, Theme.col(0xD8DCE3, 0x1F1F23)));
            g2.fillRect(0, 0, w, h);
            /* 中心光晕 */
            g2.setPaint(new RadialGradientPaint(w / 2f, h / 2f, w * 0.42f,
                    new float[]{0f, 1f},
                    new Color[]{new Color(0xFF, 0xFF, 0xFF, 120), new Color(0xFF, 0xFF, 0xFF, 0)}));
            g2.fillRect(0, 0, w, h);
            g2.setColor(Theme.col(0xA6ADBA, 0x57575E));
            g2.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 58));
            FontMetrics fm = g2.getFontMetrics();
            String s = "♪";
            g2.drawString(s, (w - fm.stringWidth(s)) / 2, (h - fm.getHeight()) / 2 + fm.getAscent());
        }
    }

    /** 扁平文字按钮（无背景，悬停变亮，用于顶部工具栏，与状态文字同视觉层级） */


    /** 圆角渐变按钮 */


    /** 圆形图标按钮（自绘图标，不依赖字体符号） */


    /** 现代化滑条 UI（进度条/音量/均衡器通用） */


    /** 深色滚动条 */
    /** 白色简洁氛围背景面板（窗口根背景：极浅灰 → 白） */


    /** 圆角面板边框（浅灰描边），白色简洁卡片感 */


    /** 顶部 1px 浅灰分隔线 */


    /** 顶部品牌徽章（渐变圆角方块 + 音符），替代纯文本 ♪ */


    /** 浅灰滚动条 */

}
