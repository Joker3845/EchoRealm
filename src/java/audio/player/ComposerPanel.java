package audio.player;

import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.ShortMessage;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 多轨编曲台（DAW 雏形）：钢琴卷帘画音符 + 多音轨多音色 + 节拍器 + 轻量合成引擎 + 导出 WAV。
 * 纯 Java 无外部依赖：音符按拍放置，音高用 MIDI 编号（48=C3 ~ 83=C6）。
 */
public class ComposerPanel extends JPanel {

    /* ==================== 数据模型 ==================== */
    static class Note {
        double start;   /* 起始拍 */
        double dur;     /* 时长（拍） */
        int pitch;      /* MIDI 音高 48-83 */
        double vel = 0.8;  /* 力度 0.1-1.0（渲染音量） */
        Note(double s, double d, int p) { start = s; dur = d; pitch = p; }
    }
    static class Track {
        String name;
        int instrument = 0;         /* 音色索引 */
        double volume = 1.0;        /* 0-2 */
        boolean solo = false, mute = false;
        Color color;
        List<Note> notes = new ArrayList<>();
        String audioFile = null;    /* 音频轨：WAV 路径（非 null 表示音频轨，无音符） */
        double audioStart = 0;      /* 音频轨在卷帘上的起始拍 */
        String sampleFile = null;   /* 采样音色（instrument 17）的 WAV 采样路径 */
        double pan = 0;             /* 声像 -1..1（-1 全左 / 1 全右 / 0 居中） */
        double reverb = 0;          /* 混响 0..1（0=干声） */
        List<double[]> volEnv = new ArrayList<>();  /* 音量包络控制点 {拍, 音量 0-1.5}，空=恒定 1.0 */
        List<double[]> panEnv = new ArrayList<>();  /* C1 声像自动化控制点 {拍, 声像 -1..1}，空=用静态 pan */
        double eqLow = 0;           /* 低频增益 dB -6..6 */
        double eqHigh = 0;          /* 高频增益 dB -6..6 */
        double delayMs = 0;         /* 延迟回声毫秒 0..500 */
        double delayFb = 0;         /* 延迟反馈 0..0.6 */
        double sendReverb = 0.15;   /* C5 发送到混响总线 0..1（默认 15% 轻微空间感） */
        double sendDelay = 0;       /* C5 发送到延迟总线 0..1 */
        int[] wavePeaks = null;     /* 音频轨波形峰值缓存（迷你波形显示） */
        int[] waveFull = null;      /* D5 全波形峰值缓存（2048 段，卷帘/波形编辑器绘制） */
        double audioDurS = 0;       /* D5 音频轨总时长（秒，缓存） */
        double trimStart = 0;       /* D5 裁剪起点（秒，0=文件开头） */
        double trimEnd = -1;        /* D5 裁剪终点（秒，-1=文件末尾） */
        double fadeInS = 0;         /* D5 淡入时长（秒，从裁剪起点起） */
        double fadeOutS = 0;        /* D5 淡出时长（秒，到裁剪终点止） */
        String srcPath = null;      /* 音频轨源文件路径（原曲路径，用于查 music_meta 的 BPM/调性） */
        java.util.List<ChordBlock> chordBlocks = new java.util.ArrayList<>();  /* 和弦识别轨：检测标签（渲染 + 试听） */
        boolean collapsed = false;   /* 3.0 轨道头折叠：只留名称+控制行（▶/▼） */
        String group = null;         /* 4.0 大1：轨道分组名（null=无组） */
        String note = null;          /* 4.0 小3：轨道备注标签 */
        List<RegionEdit> regions = new ArrayList<>();   /* 4.0 波形专业版：区域编辑列表（选区静音/增益/交叉淡化） */
        List<SampleSlice> slices = null;   /* 4.0 采样器2.0：非 null=切片轨（鼓点/网格切分，按琴键原速触发切片） */
        String audioBundle = null;   /* .ere 工程包：包内音频轨相对路径（导出时填，导入时据此改写 audioFile） */
        String srcBundle = null;     /* .ere 工程包：包内原始音频相对路径（原曲 flac/mp3） */
        String sampleBundle = null;  /* .ere 工程包：包内采样相对路径 */
        boolean missing = false;     /* 导入时素材缺失标记（音轨保留但播放静音，状态栏提示） */
        Track(String n, int inst, Color c) { name = n; instrument = inst; color = c; }
    }
    /** 4.0 波形编辑器专业版：区域编辑（选区静音 / 区域增益 / 交叉淡化），时间轴为原文件秒，与 trim 同坐标系 */
    static class RegionEdit {
        double start, end;       /* 秒 */
        double gain = 1.0;       /* 增益系数：0=静音，1=无效果 */
        double fadeIn = 0;       /* 选区起点方向淡入比例（占选区时长，0-1） */
        double fadeOut = 0;      /* 选区终点方向淡出比例（0-1） */
        RegionEdit(double s, double e) { start = s; end = e; }
    }
    /** 4.0 采样器2.0：切片（鼓点/节拍网格切分产物），key=触发琴键 MIDI，原速播放不改音色 */
    static class SampleSlice {
        double start, end;       /* 原 WAV 秒 */
        int key;                 /* 触发琴键 */
        SampleSlice(double s, double e, int k) { start = s; end = e; key = k; }
    }
    /** 和弦识别块（渲染标签 + 点击试听用），由 importChords 写入识别轨 */
    static class ChordBlock {
        double beat;       /* 起始拍 */
        double durBeats;   /* 持续拍 */
        String name;       /* 和弦名，如 C、Am7 */
        boolean lowConf;   /* 低置信标记（渲染 ? + 变暗） */
        ChordBlock(double b, double d, String n, boolean lc) { beat = b; durBeats = d; name = n; lowConf = lc; }
    }
    /** 和弦识别结果：与 chord_detect.py 输出 JSON 字段一一对应（Gson 直接反序列化） */
    public static class DetectedChord {
        public double start, end;      /* 秒 */
        public double beat, dur_beats; /* 拍（Python 按检出 BPM 已对齐） */
        public String root, quality, name;
        public double confidence;
        public boolean low_conf;
    }
    /** chord_detect.py 顶层 JSON：{ok, bpm, key, chords:[...]} */
    public static class ChordResult {
        public boolean ok;
        public double bpm;
        public String key;
        public java.util.List<DetectedChord> chords;
    }

    /* ==================== 常量 ==================== */
    private static final int BASE_MIDI = 48;          /* 最低键 C3 */
    private static final int KEYS = 36;               /* C3-C6 */
    private double totalBeats = 32;   /* 小节容量（拍），扒谱导入时可动态扩展 */
    private int cellW = 40;                               /* 每拍像素宽（随窗口宽度自适应，避免底部横条） */
    private boolean cellLocked = false;                   /* 3.0 Ctrl+滚轮手动缩放时锁定每拍宽度 */
    private static final int ROW_H = 14;              /* 每键行高 */
    private static final int KEY_W = 52;              /* 钢琴键区宽 */
    private static final int RULER_H = 26;            /* 顶部时间线标尺高度 */
    private static final int SR = 44100;
    public static final String[] INST_NAMES = {"钢琴", "电钢", "贝斯", "弦乐", "吉他", "风琴", "铃", "鼓", "电吉他", "萨克斯", "合唱", "木琴", "古筝", "二胡", "笛子", "琵琶", "古琴", "采样"};
    private static final Color[] TRACK_COLORS = {
            new Color(0x5B, 0x8D, 0xEF), new Color(0x4F, 0xC3, 0xA1), new Color(0x4D, 0xD0, 0xE1),
            new Color(0xFF, 0xA7, 0x26), new Color(0xF0, 0x62, 0x92), new Color(0x8B, 0x7C, 0xF6),
            new Color(0xFF, 0xC9, 0x6B), new Color(0x4D, 0xB6, 0xAC)};

    /* ==================== 暗色主题（3.0：跟随主程序 Theme，编曲台打开时 applyTheme() 同步） ==================== */
    /* 设计令牌（方案 V1.0）：低饱和深蓝黑底 + 轨道语义色，全站一致 */
    private static Color BG0      = new Color(0x10, 0x15, 0x1C);  /* 背景 0：窗口最深 */
    private static Color BG       = new Color(0x15, 0x1B, 0x24);  /* 背景 1：编曲区/面板 */
    private static Color BG2      = new Color(0x1B, 0x23, 0x30);  /* 背景 2：工具条/走带/控件 */
    private static Color BG3      = new Color(0x22, 0x2B, 0x3A);  /* 背景 3：按钮/悬停 */
    private static Color LINE     = new Color(0x2C, 0x36, 0x48);  /* 边框/网格细线（拍线、分隔线） */
    private static Color LINE2    = new Color(0x39, 0x45, 0x5A);  /* 边框强/小节线/控件描边 */
    private static Color GRID     = LINE;                          /* 卷帘拍线 */
    private static Color GRID_ACC = LINE2;                         /* 卷帘小节线 */
    private static Color TEXT     = new Color(0xF3, 0xF6, 0xFB);  /* 文字主（近纯白，高对比） */
    private static Color SUB      = new Color(0xA9, 0xB4, 0xC5);  /* 文字次（提亮一档，暗底可读） */
    private static Color DIM      = new Color(0x5C, 0x67, 0x78);  /* 文字弱 */
    private static Color SEL      = new Color(0x3A, 0x4A, 0x6B);  /* 选中行/音符 */
    private static Color PLAY     = new Color(0xFF, 0x5C, 0x5C);  /* 播放头/录制 */
    private static Color GOLD     = new Color(0xFF, 0xC9, 0x6B);  /* 循环区间/强调 */
    private static Color KEYW     = new Color(0xE4, 0xE9, 0xF2);  /* 白键 */
    private static Color KEYB     = new Color(0x0B, 0x0F, 0x16);  /* 黑键 */

    /* ==================== X2 快捷键自定义（v3.3） ==================== */
    private static final String HK_FILE = System.getProperty("user.dir") + "\\hotkey_config.json";   /* 软件配置目录，独立于歌曲缓存/工程 */
    private static final String[] HK_ACTIONS  = {"play", "addTrack", "transcribe", "undo", "screenshot"};
    private static final String[] HK_LABELS   = {"播放 / 暂停", "新增轨道", "一键扒谱", "撤销", "截图保存工程画面"};
    private static final String[] HK_DEFAULTS = {"pressed SPACE", "ctrl pressed T", "ctrl pressed P", "ctrl pressed Z", "ctrl shift pressed S"};
    private final java.util.Map<String, String> hotkeys = new java.util.LinkedHashMap<>();   /* action -> KeyStroke toString */
    private volatile boolean hkCapturing = false;   /* 设置面板捕获模式：下一次按键被捕获为新快捷键 */
    private String hkCaptureAction = null;          /* 正在捕获的 action */
    private JDialog hkDialog;                       /* 快捷键设置面板 */
    private JPanel hkRows;                          /* 设置面板行列表（动态刷新） */

    /** 3.0：编曲台恒为专业深色（不随主程序浅色主题漂白 —— 之前 applyTheme 浅色分支把 BG2 改成白色，
        导致按钮平时白、悬停深、移开又白，永远恢复不了深色） */
    static void applyTheme() {
        BG0      = new Color(0x10, 0x15, 0x1C);
        BG       = new Color(0x15, 0x1B, 0x24);
        BG2      = new Color(0x1B, 0x23, 0x30);
        BG3      = new Color(0x22, 0x2B, 0x3A);
        LINE     = new Color(0x2C, 0x36, 0x48);
        LINE2    = new Color(0x39, 0x45, 0x5A);
        GRID     = LINE;
        GRID_ACC = LINE2;
        TEXT     = new Color(0xE6, 0xEB, 0xF4);
        SUB      = new Color(0x8A, 0x93, 0xA6);
        DIM      = new Color(0x5C, 0x67, 0x78);
        SEL      = new Color(0x1F, 0x3A, 0x2E);   /* V4.0：选中高亮统一为聆境绿同族（原 0x3A4A6B 蓝色调） */
        PLAY     = new Color(0xFF, 0x5C, 0x5C);
        GOLD     = new Color(0xFF, 0xC9, 0x6B);
        KEYW     = new Color(0xE4, 0xE9, 0xF2);
        KEYB     = new Color(0x0B, 0x0F, 0x16);
    }

    /** 3.0 深色滚动条（复用主程序 DarkScrollBarUI，深色轨道 + 主色滑块） */
    private static void darkScroll(JScrollPane sp) {
        sp.getVerticalScrollBar().setUI(new DarkScrollBarUI());
        sp.getHorizontalScrollBar().setUI(new DarkScrollBarUI());
        sp.getVerticalScrollBar().setPreferredSize(new Dimension(8, 0));
    }

    /** 3.0 专业滑块：BasicUI + 深色轨道 + 主色高亮（Windows 系统滑块在深色下是白 track，滑动一片白） */
    private static void darkSlider(javax.swing.JSlider s) {
        s.setUI(new javax.swing.plaf.basic.BasicSliderUI(s));
        s.setOpaque(true);
        s.setBackground(BG2);
        s.setForeground(Theme.C_ACCENT);
        s.setBorder(null);
    }

    /** 3.0 轨道头迷你 toggle（M/S/工具行）：小字号紧凑样式，选中时主色高亮（4.0.3 改用 DawButtonUI 自绘圆角） */
    private static void miniToggle(AbstractButton b) {
        b.setUI(new DawButtonUI(true));
        b.setBackground(BG2);
        b.setForeground(TEXT);
        b.setFocusPainted(false);
        b.setFont(new Font("Microsoft YaHei", Font.BOLD, 9));
        b.setMargin(new Insets(0, 6, 0, 6));
        b.setBorder(BorderFactory.createEmptyBorder());
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.getModel().addChangeListener(e -> {
            ButtonModel m = (ButtonModel) e.getSource();
            b.setBackground(m.isSelected() ? Theme.C_ACCENT : new Color(0x20, 0x2A, 0x3A));
            b.setForeground(m.isSelected() ? Color.WHITE : TEXT);
        });
    }

    /** 4.0.3 专业 DAW 按钮 UI：自绘圆角 + 悬停/按下/选中三态（替换 BasicButtonUI 灰块，编曲台全部按钮统一升级）。
     *  选中=聆境绿实心白字；悬停=提亮；按下=内压变深；常态=BG3。compact=true 用于 M/S 等迷你按钮 */
    static class DawButtonUI extends javax.swing.plaf.basic.BasicButtonUI {
        private final boolean compact;
        DawButtonUI(boolean compact) { this.compact = compact; }
        @Override public void installUI(JComponent c) {
            super.installUI(c);
            AbstractButton b = (AbstractButton) c;
            b.setOpaque(false);
            b.setFocusPainted(false);
            b.setBorderPainted(false);
            b.setContentAreaFilled(false);
            b.setRolloverEnabled(true);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }
        @Override public void paint(Graphics g, JComponent c) {
            AbstractButton b = (AbstractButton) c;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = c.getWidth(), h = c.getHeight();
            int arc = compact ? 6 : 8;
            ButtonModel m = b.getModel();
            boolean sel = m.isSelected();
            Color base;
            if (sel) base = Theme.C_ACCENT;
            else if (m.isPressed()) base = new Color(0x16, 0x1E, 0x2A);
            else if (m.isRollover()) base = new Color(0x2C, 0x38, 0x4B);
            else base = BG3;
            g2.setColor(base);
            g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc);
            if (sel) {
                g2.setColor(new Color(0xB6, 0xFF, 0x5C, 130));
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);
            } else {
                g2.setColor(new Color(LINE.getRed(), LINE.getGreen(), LINE.getBlue(), 170));
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);
            }
            g2.setFont(c.getFont());
            FontMetrics fm = g2.getFontMetrics();
            String t = b.getText();
            if (t != null && !t.isEmpty()) {
                Color fg;
                if (sel) fg = Color.WHITE;
                else if (m.isRollover()) fg = Color.WHITE;
                else if (b instanceof JToggleButton) fg = SUB;
                else fg = TEXT;
                g2.setColor(fg);
                int tw = fm.stringWidth(t);
                int tx = (w - tw) / 2;
                int ty = (h + fm.getAscent() - fm.getDescent()) / 2;
                g2.drawString(t, tx, ty);
            }
            g2.dispose();
        }
    }

    /** 强制用 DawButtonUI 绘制按钮（暗色圆角 DAW 风格）；保留 noAutoColor 豁免（录音红等手动配色） */
    private static void darkButton(AbstractButton b) {
        b.setUI(new DawButtonUI(false));
        b.setBackground(BG2);
        b.setForeground(TEXT);
        b.setFocusPainted(false);
        b.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        b.setMargin(new Insets(4, 9, 4, 9));
        b.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setRolloverEnabled(true);
        b.getModel().addChangeListener(e -> {
            if (Boolean.TRUE.equals(b.getClientProperty("noAutoColor"))) return;   /* 豁免：录音红等手动配色不被覆盖 */
            /* DawButtonUI 已接管三态绘制；此处仅同步 background 供 getBackground 读取方使用 */
            ButtonModel m = (ButtonModel) e.getSource();
            if (m.isSelected()) b.setBackground(Theme.C_ACCENT);
            else b.setBackground(new Color(0x20, 0x2A, 0x3A));
        });
    }
    /** 工具行分组徽标（4.0.3：专业 DAW 工具栏按「编辑/音轨/和弦/AI/导出」分块） */
    private static JLabel groupTag(String s) {
        JLabel tag = new JLabel("  " + s + "  ");
        tag.setFont(new Font("Microsoft YaHei", Font.BOLD, 9));
        tag.setForeground(new Color(0x9A, 0xA5, 0xB8));
        tag.setOpaque(true);
        tag.setBackground(new Color(0x24, 0x2D, 0x3C));
        tag.setBorder(new EmptyBorder(1, 4, 1, 4));
        return tag;
    }
    /** 工具栏分组分隔符 */
    private static JLabel sep() {
        JLabel s = new JLabel("│");
        s.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        s.setForeground(new Color(0x3A, 0x46, 0x58));
        return s;
    }
    /** 自动换行的流式布局（专业 DAW 工具栏：窗口窄时自动折行，不会挤掉按钮） */
    private static class WrapLayout extends FlowLayout {
        WrapLayout() { super(FlowLayout.LEFT, 8, 4); }
        @Override public Dimension preferredLayoutSize(Container target) {
            return computeSize(target, true);
        }
        @Override public Dimension minimumLayoutSize(Container target) {
            return computeSize(target, false);
        }
        private Dimension computeSize(Container target, boolean preferred) {
            synchronized (target.getTreeLock()) {
                Insets ins = target.getInsets();
                Container p = target.getParent();
                int maxW = p != null ? p.getWidth() - p.getInsets().left - p.getInsets().right : Integer.MAX_VALUE;
                if (maxW <= 10) return super.preferredLayoutSize(target);   /* 父容器尚未布局：退回默认 */
                int hgap = getHgap(), vgap = getVgap();
                int rowW = 0, rowH = 0, maxRowW = 0, totalH = ins.top + ins.bottom;
                for (int i = 0; i < target.getComponentCount(); i++) {
                    Component c = target.getComponent(i);
                    if (!c.isVisible()) continue;
                    Dimension d = preferred ? c.getPreferredSize() : c.getMinimumSize();
                    if (rowW + d.width + hgap > maxW && rowW > 0) {
                        maxRowW = Math.max(maxRowW, rowW);
                        totalH += rowH + vgap;
                        rowW = 0; rowH = 0;
                    }
                    rowW += d.width + hgap;
                    rowH = Math.max(rowH, d.height);
                }
                maxRowW = Math.max(maxRowW, rowW);
                totalH += rowH;
                return new Dimension(maxRowW, totalH + ins.top + ins.bottom);
            }
        }
        @Override public void layoutContainer(Container target) {
            synchronized (target.getTreeLock()) {
                Insets ins = target.getInsets();
                int maxW = target.getWidth() - ins.left - ins.right;
                if (maxW <= 10) { super.layoutContainer(target); return; }
                int hgap = getHgap(), vgap = getVgap();
                int x = ins.left, y = ins.top, rowH = 0;
                for (int i = 0; i < target.getComponentCount(); i++) {
                    Component c = target.getComponent(i);
                    if (!c.isVisible()) continue;
                    Dimension d = c.getPreferredSize();
                    if (x + d.width > ins.left + maxW && x > ins.left) {
                        x = ins.left;
                        y += rowH + vgap;
                        rowH = 0;
                    }
                    c.setBounds(x, y, d.width, d.height);
                    x += d.width + hgap;
                    rowH = Math.max(rowH, d.height);
                }
            }
        }
    }
    private static void darkCombo(JComboBox cb) {
        /* 自绘整个下拉框：彻底绕开 LAF 默认渲染（Windows 白底/白箭头/白列表），
           显示值文字直接 drawString，不再依赖渲染器与 LAF，任何情况下都不会再出现白底 */
        cb.setOpaque(false);
        cb.setBackground(BG2);
        cb.setForeground(TEXT);
        cb.setUI(new javax.swing.plaf.basic.BasicComboBoxUI() {
            @Override public void paint(Graphics g, JComponent c) {
                int w = c.getWidth(), h = c.getHeight();
                if (w <= 2 || h <= 2) return;
                Graphics2D g2 = (Graphics2D) g;
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                /* 深色圆角底 */
                g2.setColor(BG2);
                g2.fillRoundRect(0, 0, w, h, 6, 6);
                /* 边框：聚焦时主色，否则常规分隔线 */
                g2.setColor(c.hasFocus() ? Theme.C_ACCENT : LINE);
                g2.drawRoundRect(0, 0, w - 1, h - 1, 6, 6);
                /* 显示值文字：直接绘制（加粗提亮，保证清晰） */
                Object sel = cb.getSelectedItem();
                if (sel != null) {
                    Font f = cb.getFont() == null ? new Font("Microsoft YaHei", Font.PLAIN, 12) : cb.getFont();
                    g2.setFont(f.deriveFont(Font.BOLD));
                    FontMetrics fm = g2.getFontMetrics();
                    String s = sel.toString();
                    int avail = w - 20;   /* 预留箭头区 */
                    while (fm.stringWidth(s) > avail && s.length() > 1) s = s.substring(0, s.length() - 1);
                    g2.setColor(TEXT);
                    g2.drawString(s, 7, (h + fm.getAscent() - fm.getDescent()) / 2);
                }
                /* 右侧箭头区：深色底 + 主色三角（替代 LAF 白色箭头按钮） */
                int aw = 16, ax = w - aw;
                g2.setColor(BG3);
                g2.fillRoundRect(ax, 0, aw, h, 6, 6);
                g2.setColor(Theme.C_ACCENT);
                int cx = ax + aw / 2, cy = h / 2;
                g2.fillPolygon(new int[]{cx - 4, cx + 4, cx}, new int[]{cy - 2, cy - 2, cy + 3}, 3);
            }
            @Override public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean hasFocus) {
                g.setColor(BG2);   /* 兜底：paint() 已全量自绘，这里保持深底防叠白 */
                g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
            }
        });
        /* 显示区域/列表渲染器：保持深色（BasicComboBoxUI 内部路径兜底） */
        cb.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList list, Object value, int index,
                                                                    boolean isSelected, boolean cellHasFocus) {
                Component c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (index < 0 || isSelected) { c.setBackground(Theme.C_ACCENT); c.setForeground(Color.WHITE); }  /* 显示区+列表选中：主色底白字 */
                else { c.setBackground(BG2); c.setForeground(TEXT); }
                return c;
            }
        });
        /* 箭头按钮兜底染色（若 LAF 仍创建了默认白色箭头按钮） */
        for (int i = 0; i < cb.getComponentCount(); i++) {
            Component ab = cb.getComponent(i);
            if (ab instanceof javax.swing.plaf.basic.BasicArrowButton) {
                javax.swing.plaf.basic.BasicArrowButton b = (javax.swing.plaf.basic.BasicArrowButton) ab;
                b.setBackground(BG2);
                b.setForeground(Theme.C_ACCENT);
            }
        }
        /* 下拉列表弹窗：深色底 + 主色选中 + 深色滚动条（构造时取不到就每次弹出前再强制一次） */
        cb.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            @Override public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {
                try {
                    Object pop = cb.getAccessibleContext().getAccessibleChild(0);
                    if (pop instanceof javax.swing.plaf.basic.ComboPopup) {
                        JList jl = ((javax.swing.plaf.basic.ComboPopup) pop).getList();
                        jl.setBackground(BG2);
                        jl.setForeground(TEXT);
                        jl.setSelectionBackground(Theme.C_ACCENT);
                        jl.setSelectionForeground(Color.WHITE);
                        JScrollPane sp2 = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, jl);
                        if (sp2 != null) darkScroll(sp2);   /* 弹窗滚动条：Windows 白色 */
                    }
                } catch (Exception ignored) {}
            }
            @Override public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {}
            @Override public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) {}
        });
        try {
            Object pop = cb.getAccessibleContext().getAccessibleChild(0);
            if (pop instanceof javax.swing.plaf.basic.ComboPopup) {
                JList jl = ((javax.swing.plaf.basic.ComboPopup) pop).getList();
                jl.setBackground(BG2);
                jl.setForeground(TEXT);
                jl.setSelectionBackground(Theme.C_ACCENT);
                jl.setSelectionForeground(Color.WHITE);
                JScrollPane sp2 = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, jl);
                if (sp2 != null) darkScroll(sp2);   /* 弹窗滚动条：Windows 白色 */
            }
        } catch (Exception ignored) {}
    }

    /* 3.0 收尾：状态栏三色提示（0 普通灰 / 1 警告黄 / 2 错误红），停留约 4 秒自动清除 */
    private void showStatus(String msg, int kind) {
        if (statusMsg == null) return;
        statusMsg.setForeground(kind == 0 ? SUB : (kind == 1 ? new Color(0xEF, 0xAF, 0x4D) : new Color(0xF0, 0x6A, 0x6A)));
        statusMsg.setText(msg);
        if (statusTimer == null) {
            statusTimer = new javax.swing.Timer(4000, e -> statusMsg.setText(" "));
            statusTimer.setRepeats(false);
        }
        statusTimer.restart();
    }

    /* 3.0 收尾：按钮/菜单置灰刷新——工程无任何内容（无音符、无音频、无采样）时禁用「导出工程包」「截图」 */
    private void updateToolStates() {
        boolean has = false;
        for (Track t : tracks) {
            if (t != null && (!t.notes.isEmpty() || t.audioFile != null || t.sampleFile != null)) { has = true; break; }
        }
        if (snapShotBtn != null) snapShotBtn.setEnabled(has);
        if (exportMenuItem != null) exportMenuItem.setEnabled(has);
        if (masterBtn != null) masterBtn.setEnabled(has);   /* v3.7：空工程禁用一键母带 */
    }

    /* ==================== 字段 ==================== */
    private final List<Track> tracks = new ArrayList<>();
    private Track selTrack;                 /* 当前编辑轨 */
    private int bpm = 120;
    private boolean metronome = true;
    private volatile boolean playing = false;
    private volatile double playPos = 0;    /* 当前播放位置（拍） */
    private volatile Thread playThread;
    private volatile double[] trackLevels = new double[0];   /* 调音台 4.0：每轨渲染峰值（renderAll 时刷新） */
    private volatile double masterGain = 1.0;                /* 调音台 4.0：主输出增益 0-1.5（播放生效，导出不受影响） */
    private TuningConsoleDialog tuningDialog;
    private float[] renderBuf;              /* 播放/导出共用渲染缓冲 */
    private volatile boolean stopFlag = false;
    private String pendingExportMsg = null;
    /* 3.0 收尾：状态栏三色提示 + 按钮置灰 + 文件对话框路径记忆 */
    private JLabel statusMsg;
    private javax.swing.Timer statusTimer;
    private JButton snapShotBtn;                     /* 工具栏「截图」（置灰控制用） */
    private JButton masterBtn;                       /* 工具栏「一键母带」（v3.7 D3，置灰控制用） */
    private javax.swing.JMenuItem exportMenuItem;    /* 工程菜单「导出工程包」（置灰控制用） */
    private static java.io.File lastExportDir, lastShotDir, lastImportDir;
    static { java.io.File def = new java.io.File(System.getProperty("user.dir") + "\\composer_projects"); lastExportDir = def; lastShotDir = def; lastImportDir = def; }
    private boolean envEdit = false;        /* 音量包络编辑模式 */
    private boolean panEdit = false;        /* C1 声像自动化编辑模式 */
    private boolean keyPlay = false;        /* 键盘弹奏模式 */
    private boolean noteRecord = false;     /* 键盘录制模式（播放中写入卷帘） */
    private javax.sound.midi.MidiDevice midiInDev;      /* 4.3：外接 MIDI 键盘输入设备 */
    private javax.sound.midi.Transmitter midiInTrans;
    private javax.sound.midi.Receiver midiInRecv;
    private JToggleButton midiBtn = null;               /* 4.3：工具栏「MIDI 键盘」开关 */
    private double[] envDragPoint = null;   /* 正在拖动的包络控制点 */
    private List<double[]> tempoMap = new ArrayList<>();  /* 速度曲线控制点 {拍, BPM}，空=全程恒定 */
    private boolean tempoEdit = false;      /* 速度曲线编辑模式 */
    private double[] tempoDrag = null;      /* 正在拖动的速度控制点 */
    /* 4.0 编曲台剩余：自动化曲线批量编辑（框选选择 + 值增减 + 平滑，音量/声像/速度三曲线通用） */
    private java.util.Set<double[]> envSel = new java.util.HashSet<>();  /* 框选选中的控制点（引用集合） */
    private double[] envSelA = null, envSelB = null;                     /* 框选矩形角（拍, 值） */
    private boolean envBatchDragging = false;                            /* 正在拖框选矩形 */
    private int envBatchPressX = -1, envBatchPressY = -1;                /* 空白按下坐标（区分单击加点与拖框选） */
    private JButton envUpBtn, envDownBtn, envSmoothBtn;                  /* 批量操作按钮（置灰控制用） */
    private javax.swing.JDialog drumDialog = null;    /* 鼓机步进音序器 */
    private javax.swing.JToggleButton[][] drumCells = null;
    private Timer drumTimer = null;
    private final int[] DRUM_PITCHES = { 36, 38, 42, 46, 39 };   /* 底鼓/军鼓/闭镲/开镲/击掌 */
    private final String[] DRUM_NAMES = { "底鼓", "军鼓", "闭镲", "开镲", "击掌" };

    /* UI */
    private JPanel trackListPanel;
    private JPanel mixStrip;      /* 4.0.3 底部迷你混音带（纯展示：轨道通道色块+音量电平条，不加功能） */
    private boolean hideOthers = false;   /* 4.0 小4：快速隐藏非选中轨道（显示层，不影响播放） */
    /* 4.0 全局大4：工程增量自动快照（后台定时保存，崩溃可恢复；不触碰 .ere 工程读写） */
    private javax.swing.Timer autoSaveTimer = null;
    public static volatile int AUTO_SAVE_SEC = 60;   /* 快照间隔（秒）；0=关闭 */
    /* 4.0 全局大6：编曲台内 AI 总开关（与 MusicPlayerApp.AI_ENABLED 共用状态） */
    private JToggleButton aiToggle2 = null;
    private PianoRoll roll;
    private JViewport rollViewport;   /* 卷帘滚动视口（播放时自动跟随） */
    private JLabel posLabel;
    private JLabel trackInfoLabel;
    private JComboBox<String> bpmBox;
    private JToggleButton metroBtn, playBtn;
    private JToggleButton loopBtn;
    private JLabel transportTime;    /* 3.0 走带条等宽时间码 */
    private int editTool = 0;        /* 3.0 卷帘工具：0=铅笔 1=擦除 2=选择 */
    private boolean snap = true;     /* 3.0 吸附 1/4 拍网格 */
    private int snapDiv = 4;         /* 4.0 小5：每拍网格细分（2/4/8/16/32），吸附精度同步 */
    private JComboBox<String> chordRootBox, chordTypeBox, progBox;
    private JToggleButton chordToggle;
    private JLabel chordHint;
    private SourceDataLine line;
    /** 内置版最小化回调（由宿主窗口注入：隐藏窗口，主程序按钮再点可恢复） */
    public Runnable onMinimize;

    public ComposerPanel() {
        /* 3.0：ToolTip 恒为深色（编曲台界面恒深色，与主程序主题无关；
           Windows 默认白底黄框提示在深色界面"悬停就冒白"） */
        UIManager.put("ToolTip.background", new Color(0x20, 0x26, 0x2F));
        UIManager.put("ToolTip.foreground", new Color(0xE6, 0xEC, 0xF2));
        UIManager.put("ToolTip.border", BorderFactory.createLineBorder(new Color(0x39, 0x42, 0x4E)));
        setLayout(new BorderLayout(6, 6));
        setBorder(new EmptyBorder(10, 10, 10, 10));
        setBackground(BG);
        /* C2 采样器（v3.11 攒批期内）：拖入 WAV 文件自动生成采样轨（音高映射琴键，画音符/键盘弹奏触发） */
        setTransferHandler(new TransferHandler() {
            @Override public boolean canImport(TransferSupport support) {
                return support.isDrop() && support.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
            }
            @Override public boolean importData(TransferSupport support) {
                if (!canImport(support)) return false;
                try {
                    @SuppressWarnings("unchecked")
                    java.util.List<java.io.File> files = (java.util.List<java.io.File>) support.getTransferable()
                            .getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
                    int added = 0;
                    for (java.io.File f : files) {
                        if (f.getName().toLowerCase().endsWith(".wav") && f.isFile()) { addSampleTrack(f); added++; }
                    }
                    if (added > 0) {
                        statusMsg.setText("拖入 " + added + " 个采样，已生成采样音轨（画音符或键盘弹奏按音高触发）");
                        roll.repaint();
                        return true;
                    }
                } catch (Exception ignored) {}
                return false;
            }
        });
        /* 默认 3 轨：旋律(钢琴)/伴奏(弦乐)/贝斯 */
        tracks.add(new Track("旋律", 0, TRACK_COLORS[0]));
        tracks.add(new Track("伴奏", 3, TRACK_COLORS[1]));
        tracks.add(new Track("贝斯", 2, TRACK_COLORS[2]));
        selTrack = tracks.get(0);
        buildToolbar();
        trackListPanel = buildTrackList();
        add(trackListPanel, BorderLayout.WEST);
        roll = new PianoRoll();
        JScrollPane rollScroll = new JScrollPane(roll,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        rollScroll.getViewport().setBackground(BG0);
        rollScroll.setBorder(BorderFactory.createLineBorder(BG3));
        darkScroll(rollScroll);   /* 3.0：深色滚动条（Windows 白色滚动条在深色下扎眼） */
        rollScroll.setPreferredSize(new Dimension(920, 520));   /* 显式卷帘区尺寸，防止窗口被压成扁条 */
        rollViewport = rollScroll.getViewport();
        /* 卷帘宽度自适应：窗口拉宽时每拍像素变大，音符跟着拉伸，永不出现底部水平滚动条 */
        rollViewport.addChangeListener(e -> {
            int avail = Math.max(0, rollViewport.getExtentSize().width - KEY_W - 24);
            int newCell = Math.max(28, (int) totalBeats == 0 ? 40 : avail / (int) totalBeats);
            if (!cellLocked && newCell != cellW) {   /* 3.0 Ctrl+滚轮手动缩放时锁定，不被自适应覆盖 */
                cellW = newCell;
                roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
                roll.revalidate();
                roll.repaint();
            }
        });
        add(rollScroll, BorderLayout.CENTER);
        JPanel status = new JPanel(new BorderLayout(10, 0));
        status.setOpaque(false);
        status.setBorder(new EmptyBorder(3, 10, 3, 10));
        trackInfoLabel = new JLabel("");
        trackInfoLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        trackInfoLabel.setForeground(TRACK_COLORS[0]);
        status.add(trackInfoLabel, BorderLayout.WEST);
        statusMsg = new JLabel(" ", SwingConstants.CENTER);   /* 3.0 收尾：三色状态提示（灰/黄/红） */
        statusMsg.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        statusMsg.setForeground(SUB);
        status.add(statusMsg, BorderLayout.CENTER);
        posLabel = new JLabel("位置 0/128 拍 · 音高 C3");
        posLabel.setFont(new Font("Consolas", Font.BOLD, 12));   /* 4.0.3：等宽时间码风格 */
        posLabel.setForeground(new Color(0x53, 0xE9, 0xA6));
        status.add(posLabel, BorderLayout.EAST);
        /* 4.0.3：底部混音带（纯展示）+ 状态栏（专业 DAW 三段式布局收尾） */
        JPanel south = new JPanel();
        south.setLayout(new BoxLayout(south, BoxLayout.Y_AXIS));
        south.setOpaque(false);
        mixStrip = buildMixStrip();
        south.add(mixStrip);
        south.add(status);
        add(south, BorderLayout.SOUTH);
    }

    /* ==================== 顶部工具栏 ==================== */
    /** 3.0 专业走带条（Transport Bar）：播放(绿主键)/停止/录音 + 节拍器/循环 + BPM + 等宽时间码，
        独立一行置于工具按钮之上，观感对齐专业 DAW */
    private JPanel buildTransport() {
        JPanel t = new JPanel(new BorderLayout(12, 0));
        t.setOpaque(true);
        t.setBackground(BG2);
        t.setBorder(new EmptyBorder(7, 12, 7, 12));
        /* 左：标题 + 副标题（专业 DAW：品牌区固定左置） */
        JPanel titleBox = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        titleBox.setOpaque(false);
        JLabel appTitle = new JLabel("聆境编曲台");
        appTitle.setFont(new Font("Microsoft YaHei", Font.BOLD, 15));
        appTitle.setForeground(TEXT);
        titleBox.add(appTitle);
        JLabel appSub = new JLabel("AI 扒谱 · 编曲 · 混音 · 导出");
        appSub.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        appSub.setForeground(SUB);
        titleBox.add(appSub);
        t.add(titleBox, BorderLayout.WEST);
        /* 中：走带控制组 */
        JPanel mid = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        mid.setOpaque(false);
        /* 播放：绿色实心主键（选中=深绿） */
        playBtn = new JToggleButton("播放", false);
        playBtn.setUI(new javax.swing.plaf.basic.BasicButtonUI());
        playBtn.setFocusPainted(false);
        playBtn.setToolTipText("播放/暂停（空格键）");
        playBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        playBtn.setForeground(Color.WHITE);
        playBtn.setBackground(Theme.C_ACCENT);
        playBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        playBtn.addActionListener(e -> { if (playBtn.isSelected()) startPlay(); else stopPlay(); });
        playBtn.getModel().addChangeListener(e -> {
            ButtonModel m = playBtn.getModel();
            if (m.isSelected()) playBtn.setBackground(Theme.C_ACCENT2);
            else if (m.isRollover()) playBtn.setBackground(Theme.C_ACCENT.brighter());
            else playBtn.setBackground(Theme.C_ACCENT);
        });
        mid.add(playBtn);
        /* 停止 / 录音 */
        JButton stopBtn = new JButton("停止");
        darkButton(stopBtn);
        stopBtn.setToolTipText("停止播放，回到曲头");
        stopBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        stopBtn.addActionListener(e -> { stopPlay(); playPos = 0; roll.repaint(); });
        mid.add(stopBtn);
        recordBtn = new JToggleButton("录音", false);
        darkButton(recordBtn);
        recordBtn.setToolTipText("用麦克风录下你的演唱/弹唱，停止后自动保存 WAV 并扒谱成「我的歌声」音轨");
        recordBtn.addActionListener(e -> toggleRecord());
        mid.add(recordBtn);
        JButton tuningBtn = new JButton("调音台");
        darkButton(tuningBtn);
        tuningBtn.setToolTipText("调音台 4.0：每轨音量推子 · 声像 · EQ 低高 · 静音独奏 · 实时电平，播放/导出即时生效");
        tuningBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        tuningBtn.addActionListener(e -> openTuningDialog());
        mid.add(tuningBtn);
        /* 4.0 调音台迁回：多轨录音面板（增益校准 · 相位翻转 · 峰值保持 · RMS · 过载监测）重新挂回编曲台工具栏 */
        JButton recPanelBtn = new JButton("多轨录音");
        darkButton(recPanelBtn);
        recPanelBtn.setToolTipText("调音台 4.0 录音侧：多输入设备录音 · 增益校准(-12~+12dB) · 相位翻转 · 峰值保持 · RMS · 削波过载监测");
        recPanelBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        recPanelBtn.addActionListener(e -> openMultiRecDialog());
        mid.add(recPanelBtn);
        /* 4.0 全局大6：编曲台内 AI 总开关（与主界面顶栏「AI 开/关」共用同一状态） */
        aiToggle2 = new JToggleButton(audio.player.MusicPlayerApp.AI_ENABLED ? "AI 开" : "AI 关",
                audio.player.MusicPlayerApp.AI_ENABLED);
        darkButton(aiToggle2);
        aiToggle2.setToolTipText("AI 总开关（与主界面顶栏同步）：关闭后编曲台扒谱/录音、歌库分离/识别全部禁用");
        aiToggle2.addActionListener(e -> {
            audio.player.MusicPlayerApp.AI_ENABLED = aiToggle2.isSelected();
            aiToggle2.setText(audio.player.MusicPlayerApp.AI_ENABLED ? "AI 开" : "AI 关");
            showStatus(audio.player.MusicPlayerApp.AI_ENABLED ? "AI 总开关已开启" : "AI 总开关已关闭（AI 入口全部禁用）", 0);
        });
        mid.add(aiToggle2);
        mid.add(sep());
        /* 节拍器 / 循环 */
        metroBtn = new JToggleButton("节拍器", true);
        darkButton(metroBtn);
        metroBtn.setToolTipText("播放时打拍子");
        metroBtn.addActionListener(e -> metronome = metroBtn.isSelected());
        mid.add(metroBtn);
        loopBtn = new JToggleButton("循环", false);
        darkButton(loopBtn);
        loopBtn.setToolTipText("循环播放：播到结尾自动从头再来（试听副歌/伴奏超好用）");
        loopBtn.addActionListener(e -> loopPlay = loopBtn.isSelected());
        mid.add(loopBtn);
        mid.add(sep());
        /* BPM + 拍号 */
        JLabel bpmLab = new JLabel("BPM");
        bpmLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        bpmLab.setForeground(SUB);
        mid.add(bpmLab);
        bpmBox = new JComboBox<>(new String[]{"60", "70", "76", "80", "90", "100", "110", "120", "140", "160", "180", "200"});
        bpmBox.setSelectedItem("120");
        bpmBox.setMaximumSize(new Dimension(62, 24));
        bpmBox.setPreferredSize(new Dimension(62, 24));   /* 固定框宽：显示区足够放下 BPM 数值，避免被压缩成细缝 */
        bpmBox.setToolTipText("工程 BPM（和弦识别/人声旋律/音频拉伸共用同一速度基准）");
        bpmBox.addActionListener(e -> bpm = Integer.parseInt((String) bpmBox.getSelectedItem()));
        darkCombo(bpmBox);
        mid.add(bpmBox);
        JLabel sigLab = new JLabel("4/4");
        sigLab.setFont(new Font("Consolas", Font.BOLD, 13));
        sigLab.setForeground(SUB);
        sigLab.setToolTipText("拍号 4/4（小节 = 4 拍）");
        mid.add(sigLab);
        /* 时间码（等宽，主色，DAW 风格）：亮薄荷绿高对比，暗底醒目 */
        transportTime = new JLabel("00:00.00 · 0/" + (int) totalBeats + " 拍", SwingConstants.RIGHT);
        transportTime.setFont(new Font("Consolas", Font.BOLD, 17));
        transportTime.setForeground(new Color(0x53, 0xE9, 0xA6));
        transportTime.setBorder(new EmptyBorder(0, 10, 0, 2));
        mid.add(transportTime);
        t.add(mid, BorderLayout.CENTER);
        /* 右：工程菜单 */
        t.add(buildProjectMenu(), BorderLayout.EAST);
        return t;
    }

    /** 4.0.3 底部迷你混音带（纯展示，不加功能）：每轨一个通道（色条+名称+音量电平条+M/S 标），右端主输出。
     *  自绘 JPanel，随 refreshTrackList() 刷新；无鼠标交互，只做 DAW 观感 */
    private JPanel buildMixStrip() {
        JPanel strip = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int W = getWidth(), H = getHeight();
                g2.setColor(BG);
                g2.fillRect(0, 0, W, H);
                int chW = 96, gap = 8, y = 5, chH = 26;
                int left = 10, right = 126;
                int n = 0;
                for (Track t : tracks) {
                    if (hideOthers && t != selTrack) continue;
                    int x = left + n * (chW + gap);
                    if (x + chW > W - right) break;
                    n++;
                    /* 通道底 */
                    g2.setColor(new Color(0x1B, 0x23, 0x30));
                    g2.fillRoundRect(x, y, chW, chH, 6, 6);
                    /* 左色条 */
                    g2.setColor(t.color);
                    g2.fillRoundRect(x + 3, y + 4, 5, chH - 8, 3, 3);
                    /* 名称缩写 */
                    g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                    g2.setColor(t == selTrack ? Color.WHITE : SUB);
                    String nm = t.name;
                    if (nm.length() > 5) nm = nm.substring(0, 5);
                    g2.drawString(nm, x + 13, y + 13);
                    /* 音量电平条 */
                    double v = Math.max(0.02, Math.min(1, t.volume / 2.0));
                    int bx = x + 13, bw = chW - 20;
                    g2.setColor(new Color(0x2A, 0x34, 0x46));
                    g2.fillRoundRect(bx, y + 17, bw, 5, 3, 3);
                    g2.setColor(t.mute ? new Color(0x55, 0x5E, 0x6C) : t.color);
                    g2.fillRoundRect(bx, y + 17, Math.max(4, (int) (bw * v)), 5, 3, 3);
                    /* M/S 标 */
                    if (t.solo) { g2.setColor(new Color(0xB6, 0xFF, 0x5C)); g2.drawString("S", x + chW - 24, y + 13); }
                    if (t.mute) { g2.setColor(new Color(0xF0, 0x6A, 0x6A)); g2.drawString("M", x + chW - 14, y + 13); }
                }
                /* 主输出 */
                int ox = W - right + 6;
                g2.setColor(new Color(0x24, 0x2D, 0x3C));
                g2.fillRoundRect(ox, y, right - 12, chH, 6, 6);
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                g2.setColor(TEXT);
                g2.drawString("主输出", ox + 10, y + 13);
                g2.setColor(new Color(0x2A, 0x34, 0x46));
                g2.fillRoundRect(ox + 10, y + 17, 82, 5, 3, 3);
                g2.setColor(Theme.C_ACCENT);
                g2.fillRoundRect(ox + 10, y + 17, 58, 5, 3, 3);
                g2.dispose();
            }
        };
        strip.setPreferredSize(new Dimension(120, 36));
        strip.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        strip.setOpaque(true);
        strip.setBackground(BG);
        strip.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, LINE));
        return strip;
    }

    private void buildToolbar() {
        JPanel bar = new JPanel(new WrapLayout());
        bar.setOpaque(false);
        JButton dupBtn = new JButton("段落");
        bar.add(groupTag("导出"));
        dupBtn.setToolTipText("把选中轨全部音符整体复制一份到 +16 拍（做副歌/循环段）");
        darkButton(dupBtn);
        dupBtn.addActionListener(e -> duplicateSection());
        bar.add(dupBtn);
        bar.add(sep());
        JButton exportBtn = new JButton("导出 WAV");
        exportBtn.setToolTipText("把整曲渲染成 44.1k 立体声 WAV 保存");
        darkButton(exportBtn);
        exportBtn.addActionListener(e -> exportWav());
        bar.add(exportBtn);
        /* v3.7 D3：一键母带（内存处理，不改原始素材） */
        masterBtn = new JButton("一键母带");
        masterBtn.setToolTipText("一键母带：多段压缩 + -14 LUFS 响度标准化 + 硬限幅防削波；内存运算不改原始素材，支持片段预览对比，导出成品 WAV");
        darkButton(masterBtn);
        masterBtn.addActionListener(e -> openMasteringDialog());
        bar.add(masterBtn);
        snapShotBtn = new JButton("截图");
        snapShotBtn.setToolTipText("一键捕获编曲台当前画面，另存 PNG 到本地（比赛演示/工程存档截图，独立于 ere 包预览图）");
        darkButton(snapShotBtn);
        snapShotBtn.addActionListener(e -> saveScreenshot());
        bar.add(snapShotBtn);
        JButton midiBtn = new JButton("导出 MIDI");
        midiBtn.setToolTipText("把编曲导出为标准 MIDI 文件（可到 FL Studio / Cubase / MuseScore 继续编）");
        darkButton(midiBtn);
        midiBtn.addActionListener(e -> exportMidi());
        bar.add(midiBtn);
        JButton stemBtn = new JButton("分轨导出");
        stemBtn.setToolTipText("每条音轨单独导出 WAV 到一个文件夹（像真 DAW 一样进混音台精修）");
        darkButton(stemBtn);
        stemBtn.addActionListener(e -> exportStems());
        bar.add(stemBtn);
        bar.add(sep());
        /* 3.0 卷帘工具行：铅笔 / 擦除 / 选择 + 吸附（DAW 标准工具组） */
        JToggleButton pencilBtn = new JToggleButton("铅笔", true);
        JToggleButton eraserBtn = new JToggleButton("擦除", false);
        JToggleButton selBtn = new JToggleButton("选择", false);
        for (JToggleButton tb : new JToggleButton[]{pencilBtn, eraserBtn, selBtn}) { miniToggle(tb); tb.setFocusPainted(false); }
        pencilBtn.setToolTipText("铅笔：点击卷帘添加音符（默认工具）");
        eraserBtn.setToolTipText("擦除：点击音符直接删除（不用再右键）");
        selBtn.setToolTipText("选择：点击音符选中 / 点击空白取消选中（不会误加音符）");
        pencilBtn.addActionListener(e -> { editTool = 0; eraserBtn.setSelected(false); selBtn.setSelected(false); });
        eraserBtn.addActionListener(e -> { editTool = 1; pencilBtn.setSelected(false); selBtn.setSelected(false); });
        selBtn.addActionListener(e -> { editTool = 2; pencilBtn.setSelected(false); eraserBtn.setSelected(false); });
        bar.add(pencilBtn); bar.add(eraserBtn); bar.add(selBtn);
        JToggleButton snapBtn = new JToggleButton("吸附", true);
        miniToggle(snapBtn);
        snapBtn.setFocusPainted(false);
        snapBtn.setToolTipText("吸附网格：添加音符时自动对齐网格");
        snapBtn.addActionListener(e -> snap = snapBtn.isSelected());
        bar.add(snapBtn);
        /* 4.0 小5：卷帘网格密度自定义（每拍细分，吸附精度同步） */
        JComboBox<String> gridC = new JComboBox<>(new String[]{"1/2拍", "1/4拍", "1/8拍", "1/16拍", "1/32拍"});
        gridC.setSelectedIndex(1);
        gridC.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        gridC.setPreferredSize(new Dimension(70, 24));
        gridC.setToolTipText("卷帘网格密度：每拍细分越密，画音符吸附越精细");
        gridC.addActionListener(e -> {
            int[] divs = {2, 4, 8, 16, 32};
            snapDiv = divs[Math.max(0, Math.min(divs.length - 1, gridC.getSelectedIndex()))];
            roll.repaint();
        });
        bar.add(gridC);
        bar.add(sep());
        /* 自动化编辑模式三件套：音量包络 / 声像包络 / 速度曲线（互斥 toggle，先创建后注册便于互相引用） */
        JToggleButton envBtn = new JToggleButton("音量包络", false);
        JToggleButton panEnvBtn = new JToggleButton("声像包络", false);
        JToggleButton tempoBtn = new JToggleButton("速度曲线", false);
        envBtn.setToolTipText("开启后卷帘变音量曲线编辑器：拖黄色控制点调音量（单击空白加点，右键删点，拖空白框选批量编辑）");
        darkButton(envBtn);
        envBtn.addActionListener(e -> { envEdit = envBtn.isSelected(); if (envEdit) { panEnvBtn.setSelected(false); panEdit = false; tempoBtn.setSelected(false); tempoEdit = false; } else clearEnvSel(); updateEnvSelButtons(); });
        bar.add(envBtn);
        panEnvBtn.setToolTipText("C1 自动化：开启后卷帘变声像曲线编辑器——拖青色控制点调左右声像（顶部=全右+100，底部=全左-100），单击空白加点，右键删点，拖空白框选批量编辑");
        darkButton(panEnvBtn);
        panEnvBtn.addActionListener(e -> { panEdit = panEnvBtn.isSelected(); if (panEdit) { envBtn.setSelected(false); envEdit = false; tempoBtn.setSelected(false); tempoEdit = false; } else clearEnvSel(); updateEnvSelButtons(); });
        bar.add(panEnvBtn);
        tempoBtn.setToolTipText("开启后点标尺/卷帘顶部编辑变速曲线：单击加点，上下拖改 BPM（60-220），右键删点，拖空白框选批量编辑");
        darkButton(tempoBtn);
        tempoBtn.addActionListener(e -> { tempoEdit = tempoBtn.isSelected(); if (!tempoEdit) clearEnvSel(); else { envBtn.setSelected(false); envEdit = false; panEnvBtn.setSelected(false); panEdit = false; } updateEnvSelButtons(); });
        bar.add(tempoBtn);
        /* 4.0 自动化批量：值＋ / 值− / 平滑（三种自动化编辑模式共用，有选中点才可用） */
        JButton envUpBtn = new JButton("值＋");
        envUpBtn.setToolTipText("批量调整：框选多个控制点后，整体增大数值（音量/声像 +0.1，速度 +5 BPM）");
        darkButton(envUpBtn);
        envUpBtn.setEnabled(false);
        envUpBtn.addActionListener(e -> envBatchAdjust(0.1));
        bar.add(envUpBtn);
        JButton envDownBtn = new JButton("值−");
        envDownBtn.setToolTipText("批量调整：框选多个控制点后，整体减小数值（音量/声像 −0.1，速度 −5 BPM）");
        darkButton(envDownBtn);
        envDownBtn.setEnabled(false);
        envDownBtn.addActionListener(e -> envBatchAdjust(-0.1));
        bar.add(envDownBtn);
        JButton envSmoothBtn = new JButton("平滑");
        envSmoothBtn.setToolTipText("批量平滑：对框选的控制点做三点加权平滑（1:2:1），可反复点按让曲线更平缓");
        darkButton(envSmoothBtn);
        envSmoothBtn.setEnabled(false);
        envSmoothBtn.addActionListener(e -> envBatchSmooth());
        bar.add(envSmoothBtn);
        this.envUpBtn = envUpBtn; this.envDownBtn = envDownBtn; this.envSmoothBtn = envSmoothBtn;
        JButton drumBtn = new JButton("鼓机");
        drumBtn.setToolTipText("打开 16 步鼓机步进音序器：点格写鼓点（底鼓/军鼓/闭镲/开镲/击掌），播放时高亮当前步");
        darkButton(drumBtn);
        drumBtn.addActionListener(e -> openDrumMachine());
        bar.add(drumBtn);
        JButton sampBtn = new JButton("采样器");   /* C2/4.0：采样器入口（2.0 采样库） */
        sampBtn.setToolTipText("4.0 采样器 2.0：分类采样库（鼓/乐器/人声/其他），导入留存、一键加入编曲台；采样轨右键可鼓点切片/节拍网格切分/切片映射编辑");
        darkButton(sampBtn);
        sampBtn.addActionListener(e -> openSamplerDialog());
        bar.add(sampBtn);
        JToggleButton keyBtn = new JToggleButton("键盘弹奏", false);
        keyBtn.setToolTipText("开启后电脑键盘直接当琴弹（A S D F…白键 / W E T Y…黑键，两八度，用选中轨音色）");
        darkButton(keyBtn);
        keyBtn.addActionListener(e -> keyPlay = keyBtn.isSelected());
        bar.add(keyBtn);
        /* 4.3：外接 MIDI 键盘实时输入（USB MIDI 键盘弹键即响；开「录制音符」写入选中轨） */
        JToggleButton midiKeyboardBtn = new JToggleButton("MIDI 键盘", false);
        midiKeyboardBtn.setToolTipText("外接 USB MIDI 键盘实时弹奏：插上键盘后点亮，按琴键即用选中轨音色发声；再开「录制音符」则把弹的音写进卷帘");
        darkButton(midiKeyboardBtn);
        midiKeyboardBtn.addActionListener(e -> setMidiInput(midiKeyboardBtn.isSelected(), midiKeyboardBtn));
        this.midiBtn = midiKeyboardBtn;
        bar.add(midiKeyboardBtn);
        JToggleButton recNoteBtn = new JToggleButton("录制音符", false);
        recNoteBtn.setToolTipText("开启后播放中按键盘 = 把弹的音写进卷帘当前播放位置（像 DAW 的 MIDI 录制）");
        darkButton(recNoteBtn);
        recNoteBtn.addActionListener(e -> noteRecord = recNoteBtn.isSelected());
        bar.add(recNoteBtn);
        JButton transcribeBtn = new JButton("扒谱");
        bar.add(groupTag("AI"));
        transcribeBtn.setToolTipText("AI 自动扒谱（Basic Pitch）：选择分离后的旋律 WAV，自动识别成 MIDI 音符落为新音轨");
        darkButton(transcribeBtn);
        transcribeBtn.addActionListener(e -> transcribeFromFile());
        bar.add(transcribeBtn);
        bar.add(sep());
        JButton addTrack = new JButton("＋ 音轨");
        bar.add(groupTag("音轨"));
        darkButton(addTrack);
        addTrack.setToolTipText("新增一条空白音轨（最多 6 轨，双击左侧色点可换色）");
        addTrack.addActionListener(e -> addTrack());
        bar.add(addTrack);
        JButton addAudio = new JButton("＋ 音频");
        addAudio.setToolTipText("把录音/分离结果的 WAV 作为一条音频轨放进编曲台，和音符轨一起播放混音（导出时也会混进去）");
        darkButton(addAudio);
        addAudio.addActionListener(e -> addAudioTrack());
        bar.add(addAudio);
        JButton saveBtn = new JButton("保存");
        saveBtn.setToolTipText("保存整个编曲工程（ere4.0 分层格式；ere3.0 旧工程自动升级另存）");
        darkButton(saveBtn);
        saveBtn.addActionListener(e -> saveProject());
        bar.add(saveBtn);
        JButton metaBtn = new JButton("元数据");   /* 4.0 小4：工程元数据面板 */
        metaBtn.setToolTipText("工程信息：歌名 / 歌手 / BPM / 备注（随工程保存）");
        darkButton(metaBtn);
        metaBtn.addActionListener(e -> showMetaDialog());
        bar.add(metaBtn);
        JButton openBtn = new JButton("打开");
        openBtn.setToolTipText("打开之前保存的编曲工程 JSON");
        darkButton(openBtn);
        openBtn.addActionListener(e -> openProject());
        bar.add(openBtn);
        bar.add(sep());
        JButton undoBtn = new JButton("撤销");
        bar.add(groupTag("编辑"));
        undoBtn.setToolTipText("撤销上一步操作（扒谱/一键伴奏/加轨/清空等，最多回退 20 步）");
        darkButton(undoBtn);
        undoBtn.addActionListener(e -> undo());
        bar.add(undoBtn);
        JButton hkBtn = new JButton("快捷键");
        hkBtn.setToolTipText("自定义编曲台快捷键：播放/暂停、新增轨道、一键扒谱、撤销、截图（保存到 hotkey_config.json）");
        darkButton(hkBtn);
        hkBtn.addActionListener(e -> showHotkeySettings());
        bar.add(hkBtn);
        JButton redoBtn = new JButton("重做");
        redoBtn.setToolTipText("重做被撤销的操作（Ctrl+Y）");
        darkButton(redoBtn);
        redoBtn.addActionListener(e -> redo());
        bar.add(redoBtn);
        JButton copyBtn = new JButton("复制");
        copyBtn.setToolTipText("复制选中轨全部音符（Ctrl+C）");
        darkButton(copyBtn);
        copyBtn.addActionListener(e -> copyNotes());
        bar.add(copyBtn);
        JButton pasteBtn = new JButton("粘贴");
        pasteBtn.setToolTipText("把复制的音符粘贴到选中轨（Ctrl+V，可换轨粘贴）");
        darkButton(pasteBtn);
        pasteBtn.addActionListener(e -> pasteNotes());
        bar.add(pasteBtn);
        JButton quantBtn = new JButton("量化");
        quantBtn.setToolTipText("把选中轨音符按当前网格密度量化，节奏更整齐（Ctrl+Q）");
        quantBtn.addActionListener(e -> quantizeNotes());
        bar.add(quantBtn);
        /* 4.0 大5：音符力度批量调整 */
        JButton velUp = new JButton("力度+");
        velUp.setToolTipText("选中音符力度 +10%（未选中则整轨 +10%）");
        darkButton(velUp);
        velUp.addActionListener(e -> adjustVelocity(0.1));
        bar.add(velUp);
        JButton velDown = new JButton("力度-");
        velDown.setToolTipText("选中音符力度 -10%（未选中则整轨 -10%）");
        darkButton(velDown);
        velDown.addActionListener(e -> adjustVelocity(-0.1));
        bar.add(velDown);
        JButton clearBtn = new JButton("清空");
        clearBtn.setToolTipText("清空选中轨全部音符（可 Ctrl+Z 撤销）");
        clearBtn.addActionListener(e -> { if (selTrack != null && !selTrack.notes.isEmpty()) { pushUndo(); selTrack.notes.clear(); roll.selected = null; roll.hover = null; roll.repaint(); } });
        bar.add(clearBtn);
        bar.add(sep());
        JButton demoBtn = new JButton("示例");
        demoBtn.setToolTipText("一键铺好周杰伦《晴天》8 小节（C 调 76BPM）：旋律+和弦+贝斯+鼓");
        demoBtn.addActionListener(e -> loadQingtian());
        bar.add(demoBtn);
        JButton accompBtn = new JButton("伴奏");
        accompBtn.setToolTipText("分析选中旋律轨，自动生成配套的「和弦 / 贝斯 / 鼓」三条伴奏轨（按小节推断和弦）");
        accompBtn.addActionListener(e -> autoAccompaniment());
        bar.add(accompBtn);
        bar.add(sep());
        JButton miniBtn = new JButton("最小化");
        miniBtn.setToolTipText("把编曲台窗口收起来（主窗口点「编曲台」可再打开）");
        miniBtn.addActionListener(e -> { if (onMinimize != null) onMinimize.run(); });
        bar.add(miniBtn);
        /* 和弦工具 */
        bar.add(groupTag("和弦"));
        bar.add(new JLabel("和弦"));
        chordToggle = new JToggleButton("和弦铺音", false);
        chordToggle.setToolTipText("开启后，在卷帘上点一拍 = 在选中轨铺一个和弦（根音+类型）");
        chordToggle.addActionListener(e -> chordHint.setText(chordToggle.isSelected()
                ? "和弦模式：点卷帘自动铺和弦（关掉恢复单音符）" : "（在卷帘点一拍自动铺和弦到选中轨）"));
        bar.add(chordToggle);
        chordRootBox = new JComboBox<>(new String[]{"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"});
        chordRootBox.setMaximumSize(new Dimension(60, 24));
        chordTypeBox = new JComboBox<>(new String[]{"大三和弦", "小三和弦", "属七和弦"});
        chordTypeBox.setMaximumSize(new Dimension(90, 24));
        bar.add(chordRootBox);
        bar.add(chordTypeBox);
        progBox = new JComboBox<>(new String[]{"卡农进行", "4536251", "1645 万能", "抒情"});
        progBox.setMaximumSize(new Dimension(95, 24));
        JButton progBtn = new JButton("铺模板");
        progBtn.setToolTipText("按经典和弦走向一键铺「模板和弦 + 模板贝斯」两条轨（选中旋律轨生效）");
        progBtn.addActionListener(e -> applyChordProg());
        bar.add(progBox);
        bar.add(progBtn);
        JButton chordProBtn = new JButton("和弦进阶");   /* 4.0 大4：全局替换 + 扩展模板库 + 自定义库 */
        chordProBtn.setToolTipText("4.0 和弦进阶：扩展模板库（9 组内置 + 自定义保存/删除）、全局和弦替换（块+音符联动转位）");
        darkButton(chordProBtn);
        chordProBtn.addActionListener(e -> openChordProgDialog());
        bar.add(chordProBtn);
        loadChordLib();   /* 4.0 和弦进阶：加载自定义和弦库（chord_lib.json）并刷新模板下拉 */
        JButton transBtn = new JButton("整体转调");   /* C3：整体转调 */
        transBtn.setToolTipText("C3：把整个工程所有音符 ± 半音（-12 降八度 ~ +12 升八度），和弦标签同步转调");
        darkButton(transBtn);
        transBtn.addActionListener(e -> transposeAll());
        bar.add(transBtn);
        JButton busBtn = new JButton("效果总线");   /* C5：Send/Return 总线 */
        busBtn.setToolTipText("C5：共享混响 / 延迟总线——每轨按发送量进总线，总线处理后返回叠加（真 DAW 的 Send/Return）");
        darkButton(busBtn);
        busBtn.addActionListener(e -> openBusDialog());
        bar.add(busBtn);
        chordHint = new JLabel("在卷帘点一拍自动铺和弦");
        chordHint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        chordHint.setForeground(SUB);
        bar.add(chordHint);
        /* 暗色化工具栏所有控件 */
        for (Component c : bar.getComponents()) {
            if (c instanceof AbstractButton) darkButton((AbstractButton) c);
            else if (c instanceof JComboBox) darkCombo((JComboBox) c);
            else if (c instanceof JLabel) ((JLabel) c).setForeground(TEXT);
        }
        updateToolStates();   /* 3.0 收尾：初始置灰（空工程时截图禁用） */
        /* 顶栏：品牌标题 + 专业走带条 + 工具按钮行 */
        JPanel north = new JPanel();
        north.setOpaque(false);
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        north.add(buildTransport());
        north.add(bar);
        add(north, BorderLayout.NORTH);
        /* 编辑快捷键：Ctrl+C 复制 / Ctrl+V 粘贴 / Ctrl+X 剪切 / Ctrl+Z 撤销 / Ctrl+Y 重做 / Del 删除 / Ctrl+Q 量化 */
        javax.swing.InputMap im = getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        javax.swing.ActionMap am = getActionMap();
        im.put(javax.swing.KeyStroke.getKeyStroke("control C"), "copy");
        am.put("copy", new AbstractAction() { public void actionPerformed(ActionEvent e) { copyNotes(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("control V"), "paste");
        am.put("paste", new AbstractAction() { public void actionPerformed(ActionEvent e) { pasteNotes(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("control X"), "cut");
        am.put("cut", new AbstractAction() { public void actionPerformed(ActionEvent e) { cutNotes(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("control Y"), "redo");
        am.put("redo", new AbstractAction() { public void actionPerformed(ActionEvent e) { redo(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("DELETE"), "del");
        am.put("del", new AbstractAction() { public void actionPerformed(ActionEvent e) { deleteNotes(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("control Q"), "quant");
        am.put("quant", new AbstractAction() { public void actionPerformed(ActionEvent e) { quantizeNotes(); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("UP"), "velUp");
        am.put("velUp", new AbstractAction() { public void actionPerformed(ActionEvent e) { changeVel(0.05); } });
        im.put(javax.swing.KeyStroke.getKeyStroke("DOWN"), "velDown");
        am.put("velDown", new AbstractAction() { public void actionPerformed(ActionEvent e) { changeVel(-0.05); } });
        /* 键盘弹奏：白键 A S D F G H J K L ; 黑键 W E T Y U O P（C4-F5） */
        int[][] keyMap = { {'A',60},{'W',61},{'S',62},{'E',63},{'D',64},{'F',65},{'T',66},{'G',67},{'Y',68},{'H',69},{'U',70},{'J',71},{'K',72},{'O',73},{'L',74},{'P',75},{';',76} };
        for (int[] km : keyMap) {
            final int pitch = km[1];
            im.put(javax.swing.KeyStroke.getKeyStroke((char) km[0]), "key" + pitch);
            am.put("key" + pitch, new AbstractAction() { public void actionPerformed(ActionEvent e) { playKey(pitch); } });
        }
        /* 3.0 走带快捷键：空格 = 播放/停止，S = 独奏选中轨（keyPlay 弹奏时字母键优先弹琴，S 独奏仅非弹奏模式生效） */
        im.put(javax.swing.KeyStroke.getKeyStroke("S"), "soloSel");
        am.put("soloSel", new AbstractAction() { public void actionPerformed(ActionEvent e) {
            if (keyPlay || selTrack == null) return;
            selTrack.solo = !selTrack.solo;
            refreshTrackList();
            roll.repaint();
            posLabel.setText((selTrack.solo ? "独奏：" : "取消独奏：") + selTrack.name);
        } });
        /* v3.3 快捷键自定义：播放/暂停、撤销 不再静态绑定 InputMap，改由 hotkey_config.json 驱动（dispatcher 统一处理） */
        initHotkeys();
    }

    /* ==================== 4.3：外接 MIDI 键盘实时输入 ==================== */
    private void midiStatus(String msg) {
        if (statusMsg != null) statusMsg.setText(msg);
        if (posLabel != null) posLabel.setText(msg);
    }

    /** 打开/关闭外接 MIDI 输入设备（自动跳过 Java 自带软合成器与音序器，只挑硬件输入口） */
    private void setMidiInput(boolean on, JToggleButton btn) {
        closeMidiInput();
        if (!on) { midiStatus("MIDI 键盘输入已关闭"); return; }
        try {
            javax.sound.midi.MidiDevice.Info picked = null;
            StringBuilder names = new StringBuilder();
            for (javax.sound.midi.MidiDevice.Info info : MidiSystem.getMidiDeviceInfo()) {
                String nm = info.getName() == null ? "" : info.getName();
                String low = nm.toLowerCase();
                if (low.contains("gervill") || low.contains("java sound") || low.contains("sequencer")
                        || low.contains("real time") || low.contains("realtimesequencer") || low.contains("软件")) continue;
                javax.sound.midi.MidiDevice d = MidiSystem.getMidiDevice(info);
                if (d.getMaxTransmitters() == 0) { try { d.close(); } catch (Exception ignored) {} continue; }   /* 只能收不能发的不算输入 */
                if (names.length() > 0) names.append(" / ");
                names.append(nm);
                if (picked == null) picked = info;
            }
            if (picked == null) {
                if (btn != null) btn.setSelected(false);
                midiStatus("未发现外接 MIDI 键盘：把 USB 键盘插上后再点一次「MIDI 键盘」");
                return;
            }
            javax.sound.midi.MidiDevice dev = MidiSystem.getMidiDevice(picked);
            dev.open();
            javax.sound.midi.Transmitter tr = dev.getTransmitter();
            javax.sound.midi.Receiver rec = new javax.sound.midi.Receiver() {
                @Override public void send(javax.sound.midi.MidiMessage message, long timeStamp) {
                    if (!(message instanceof ShortMessage)) return;
                    ShortMessage sm = (ShortMessage) message;
                    int cmd = sm.getCommand();
                    if (cmd == ShortMessage.NOTE_ON && sm.getData2() > 0) {
                        final int pitch = Math.max(0, Math.min(127, sm.getData1()));
                        final double vel = Math.max(0.1, Math.min(1.0, sm.getData2() / 127.0));
                        javax.swing.SwingUtilities.invokeLater(() -> acceptMidiNoteOn(pitch, vel));
                    }
                }
                @Override public void close() {}
            };
            tr.setReceiver(rec);
            midiInDev = dev; midiInTrans = tr; midiInRecv = rec;
            midiStatus("MIDI 键盘已连接：" + picked.getName() + "（弹键即响；开「录制音符」写入选中轨）");
        } catch (Throwable ex) {
            closeMidiInput();
            if (btn != null) btn.setSelected(false);
            midiStatus("MIDI 键盘连接失败：" + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    /** 收到外接键盘一个音：实时发声；「录制音符」开启时写入选中轨当前播放位置（0.5 拍） */
    private void acceptMidiNoteOn(int pitch, double vel) {
        if (selTrack == null) return;
        if (noteRecord && selTrack.audioFile == null) {
            pushUndo();
            double beat = Math.max(0, Math.min(totalBeats - 0.25, Math.floor(playPos * 2) / 2));
            Note n = new Note(beat, 0.5, pitch);
            n.vel = vel;
            selTrack.notes.add(n);
            selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
            roll.repaint();
        }
        previewNote(pitch);
        midiStatus("MIDI 输入：" + noteName(pitch) + String.format("（力度 %.2f）", vel) + (noteRecord ? " 已写入「" + selTrack.name + "」" : ""));
    }

    private void closeMidiInput() {
        try { if (midiInTrans != null) midiInTrans.close(); } catch (Exception ignored) {}
        try { if (midiInRecv != null) midiInRecv.close(); } catch (Exception ignored) {}
        try { if (midiInDev != null) midiInDev.close(); } catch (Exception ignored) {}
        midiInDev = null; midiInTrans = null; midiInRecv = null;
    }

    /** 键盘弹奏：按琴键 → 实时预览发声（选中轨音色）；录制开启则同时写入卷帘当前播放位置 */
    private void playKey(int pitch) {
        if (!keyPlay) return;
        if (noteRecord && selTrack != null) {
            pushUndo();
            double beat = Math.max(0, Math.min(totalBeats - 0.25, Math.floor(playPos * 2) / 2));
            Note n = new Note(beat, 0.5, pitch);
            n.vel = 0.85;
            selTrack.notes.add(n);
            selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
            roll.repaint();
        }
        previewNote(pitch);
    }

    /** 弹奏预览：把单个音符合成 0.7 秒音频用独立 Clip 播放（与主播放不冲突） */
    private void previewNote(int pitch) {
        previewPitches(new int[]{pitch});
    }

    /** 试听识别轨的和弦块：找到覆盖该拍的所有音符一起发声 */
    private void previewChordAt(double beat) {
        if (selTrack == null || selTrack.chordBlocks.isEmpty()) return;
        java.util.List<Integer> pits = new java.util.ArrayList<>();
        for (Note n : selTrack.notes) {
            if (beat >= n.start - 0.001 && beat < n.start + n.dur - 0.001) pits.add(n.pitch);
        }
        if (pits.isEmpty()) return;
        int[] arr = new int[pits.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = pits.get(i);
        previewPitches(arr);
    }

    /** 多音同时试听：与单音同款合成，所有音高叠加到同一缓冲后播放（按音数降增益防削波） */
    private void previewPitches(int[] pitches) {
        try {
            if (selTrack == null || pitches == null || pitches.length == 0) return;
            int sr = SR;
            int len = (int) (0.7 * sr);
            float[][] buf = new float[2][len];
            Voice v = VOICES[selTrack.instrument];
            float amp = (float) (0.5 / Math.sqrt(pitches.length));   /* 和弦多音叠放，按 √n 降幅避免削波 */
            for (int pitch : pitches) {
                double f = (selTrack.instrument == 7) ? 0 : 440.0 * Math.pow(2, (pitch - 69) / 12.0);
                renderNote(buf, 0, len, f, amp, amp, selTrack.reverb, v, selTrack.instrument == 7, pitch);
            }
            byte[] data = new byte[len * 4];
            for (int i = 0; i < len; i++) {
                short l = (short) (Math.max(-1, Math.min(1, buf[0][i])) * 32767);
                short r = (short) (Math.max(-1, Math.min(1, buf[1][i])) * 32767);
                data[i * 4] = (byte) (l & 0xFF); data[i * 4 + 1] = (byte) ((l >> 8) & 0xFF);
                data[i * 4 + 2] = (byte) (r & 0xFF); data[i * 4 + 3] = (byte) ((r >> 8) & 0xFF);
            }
            javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(sr, 16, 2, true, false);
            final javax.sound.sampled.Clip clip = javax.sound.sampled.AudioSystem.getClip();
            clip.open(fmt, data, 0, data.length);
            clip.addLineListener(e -> { if (e.getType() == javax.sound.sampled.LineEvent.Type.STOP) { try { clip.close(); } catch (Exception ignored) {} } });
            clip.start();
        } catch (Exception ignored) {}
    }

    /** 选中音符力度微调（↑ 增强 / ↓ 减弱，0.1-1.0） */
    private void changeVel(double delta) {
        Note n = roll.selected;
        if (n == null) { posLabel.setText("请先选中一个音符（单击音符），再用 ↑ ↓ 调力度"); return; }
        n.vel = Math.max(0.1, Math.min(1.0, n.vel + delta));
        posLabel.setText("力度 " + String.format("%.2f", n.vel) + "（↑ 增强 / ↓ 减弱）");
        roll.repaint();
    }

    /** 音量包络插值：在控制点之间线性插值，无控制点返回 1.0 */
    private double envAt(Track t, double beat) {
        if (t.volEnv == null || t.volEnv.isEmpty()) return 1.0;
        double[] lo = null, hi = null;
        for (double[] p : t.volEnv) {
            if (p[0] <= beat) lo = p; else { hi = p; break; }
        }
        if (lo == null) return t.volEnv.get(0)[1];
        if (hi == null) return lo[1];
        double span = Math.max(1e-5, hi[0] - lo[0]);
        double f = (beat - lo[0]) / span;
        return lo[1] + (hi[1] - lo[1]) * f;
    }

    /** 包络控制点值 → 卷帘 y 坐标（音量 0-1.5 映射到卷帘高度） */
    private int envY(double val) {
        return RULER_H + (int) ((1.0 - Math.min(1.5, Math.max(0, val)) / 1.5) * KEYS * ROW_H);
    }
    private double envVal(int y) {
        return Math.max(0, Math.min(1.5, 1.5 - (y - RULER_H) / (double) (KEYS * ROW_H) * 1.5));
    }

    /** C1 声像自动化插值：控制点之间线性插值，无控制点返回 -9 标记（用静态 pan） */
    private double panAt(Track t, double beat) {
        if (t.panEnv == null || t.panEnv.isEmpty()) return -9.0;
        double[] lo = null, hi = null;
        for (double[] p : t.panEnv) {
            if (p[0] <= beat) lo = p; else { hi = p; break; }
        }
        if (lo == null) return t.panEnv.get(0)[1];
        if (hi == null) return lo[1];
        double span = Math.max(1e-5, hi[0] - lo[0]);
        double f = (beat - lo[0]) / span;
        return lo[1] + (hi[1] - lo[1]) * f;
    }

    /** 声像控制点值 → 卷帘 y 坐标（-1..1 映射，顶部=+1 全右，底部=-1 全左） */
    private int panY(double v) {
        return RULER_H + (int) ((1.0 - (Math.max(-1, Math.min(1, v)) + 1.0) / 2.0) * KEYS * ROW_H);
    }
    private double panVal(int y) {
        double v = (RULER_H + KEYS * ROW_H - y) / (double) (KEYS * ROW_H) * 2.0 - 1.0;
        return Math.max(-1, Math.min(1, v));
    }

    /* ===== 4.0 自动化曲线批量编辑：框选/增减/平滑（音量包络、声像包络、速度曲线通用） ===== */

    /** 判断控制点 (beat,val) 是否落在当前框选矩形内 */
    private boolean envPtInSel(double beat, double val) {
        if (envSelA == null || envSelB == null) return false;
        double b0 = Math.min(envSelA[0], envSelB[0]), b1 = Math.max(envSelA[0], envSelB[0]);
        double v0 = Math.min(envSelA[1], envSelB[1]), v1 = Math.max(envSelA[1], envSelB[1]);
        return beat >= b0 - 1e-9 && beat <= b1 + 1e-9 && val >= v0 - 1e-9 && val <= v1 + 1e-9;
    }

    /** 刷新框选选中集合：按当前编辑模式遍历活动控制点列表 */
    private void refreshEnvSel() {
        envSel.clear();
        if (tempoEdit) {
            for (double[] p : tempoMap) if (envPtInSel(p[0], p[1])) envSel.add(p);
        } else if (selTrack != null && envEdit) {
            for (double[] p : selTrack.volEnv) if (envPtInSel(p[0], p[1])) envSel.add(p);
        } else if (selTrack != null && panEdit) {
            for (double[] p : selTrack.panEnv) if (envPtInSel(p[0], p[1])) envSel.add(p);
        }
        updateEnvSelButtons();
    }

    /** 批量按钮可用状态：仅对应编辑模式开启且存在选中点时可用 */
    private void updateEnvSelButtons() {
        boolean modeOn = envEdit || panEdit || tempoEdit;
        boolean has = modeOn && !envSel.isEmpty();
        if (envUpBtn != null) envUpBtn.setEnabled(has);
        if (envDownBtn != null) envDownBtn.setEnabled(has);
        if (envSmoothBtn != null) envSmoothBtn.setEnabled(has);
    }

    /** 清空框选状态（切换模式/轨道/撤销时调用） */
    private void clearEnvSel() {
        envSel.clear();
        envSelA = null; envSelB = null;
        envBatchDragging = false;
        envBatchPressX = -1; envBatchPressY = -1;
        updateEnvSelButtons();
    }

    /** 单击空白加点（音量包络）：按下后未拖动的单击在释放时创建控制点 */
    private void addVolPoint(double beat, double val) {
        if (selTrack == null) return;
        pushUndo();
        double b = Math.max(0, Math.min(totalBeats - 0.01, Math.floor(beat * 2 + 0.5) / 2));
        double[] pt = new double[]{ b, val };
        selTrack.volEnv.add(pt);
        selTrack.volEnv.sort((a, c) -> Double.compare(a[0], c[0]));
        roll.repaint();
    }

    /** 单击空白加点（声像包络） */
    private void addPanPoint(double beat, double val) {
        if (selTrack == null) return;
        pushUndo();
        double b = Math.max(0, Math.min(totalBeats - 0.01, Math.floor(beat * 2 + 0.5) / 2));
        double[] pt = new double[]{ b, val };
        selTrack.panEnv.add(pt);
        selTrack.panEnv.sort((a, c) -> Double.compare(a[0], c[0]));
        roll.repaint();
    }

    /** 单击空白加点（速度曲线） */
    private void addTempoPoint(double beat, double val) {
        pushUndo();
        double[] pt = new double[]{ beat, val };
        tempoMap.add(pt);
        tempoMap.sort((a, c) -> Double.compare(a[0], c[0]));
        roll.repaint();
    }

    /** 批量增减选中点值（值＋ / 值− 共用）：音量±0.1、声像±0.1、速度±5 BPM */
    private void envBatchAdjust(double delta) {
        if (envSel.isEmpty()) { showStatus("请先在自动化编辑模式下框选控制点（拖出选区）", 1); return; }
        pushUndo();
        List<double[]> active = tempoEdit ? tempoMap : (panEdit && selTrack != null ? selTrack.panEnv : (envEdit && selTrack != null ? selTrack.volEnv : null));
        if (active == null) { clearEnvSel(); return; }
        envSel.retainAll(active);   /* 只作用于当前轨/当前模式的控制点 */
        if (envSel.isEmpty()) { showStatus("选中点不在当前轨道/模式，已清空选择", 1); updateEnvSelButtons(); return; }
        int n = 0;
        for (double[] p : envSel) {
            if (tempoEdit) p[1] = Math.max(60, Math.min(220, p[1] + delta * 5));
            else if (panEdit) p[1] = Math.max(-1, Math.min(1, p[1] + delta));
            else p[1] = Math.max(0, Math.min(1.5, p[1] + delta));
            n++;
        }
        roll.repaint();
        showStatus("已批量调整 " + n + " 个控制点（" + (delta > 0 ? "值＋" : "值−") + "）", 0);
    }

    /** 批量平滑选中点：按拍排序后三点加权（1:2:1），首尾与相邻点取平均，可反复点按 */
    private void envBatchSmooth() {
        if (envSel.isEmpty()) { showStatus("请先框选要平滑的控制点", 1); return; }
        List<double[]> active = tempoEdit ? tempoMap : (panEdit && selTrack != null ? selTrack.panEnv : (envEdit && selTrack != null ? selTrack.volEnv : null));
        if (active == null) { clearEnvSel(); return; }
        envSel.retainAll(active);
        if (envSel.size() < 3) { showStatus("平滑至少需要 3 个选中控制点，当前 " + envSel.size() + " 个", 1); updateEnvSelButtons(); return; }
        pushUndo();
        List<double[]> sel = new ArrayList<>(envSel);
        sel.sort((a, c) -> Double.compare(a[0], c[0]));
        double[] old = new double[sel.size()];
        for (int i = 0; i < sel.size(); i++) old[i] = sel.get(i)[1];
        for (int i = 1; i < sel.size() - 1; i++) {
            sel.get(i)[1] = (old[i - 1] + 2 * old[i] + old[i + 1]) / 4.0;
        }
        sel.get(0)[1] = (old[0] + old[1]) / 2.0;
        sel.get(sel.size() - 1)[1] = (old[sel.size() - 1] + old[sel.size() - 2]) / 2.0;
        for (double[] p : sel) {
            if (tempoEdit) p[1] = Math.max(60, Math.min(220, p[1]));
            else if (panEdit) p[1] = Math.max(-1, Math.min(1, p[1]));
            else p[1] = Math.max(0, Math.min(1.5, p[1]));
        }
        roll.repaint();
        showStatus("已平滑 " + sel.size() + " 个控制点（可再点继续平滑）", 0);
    }

    /* ===== 速度曲线：拍 ↔ 样本 换算（tempoMap 控制点分段恒定 BPM） ===== */
    private double bpmAt(double beat) {
        if (tempoMap.isEmpty()) return bpm;
        double cur = bpm;
        for (double[] p : tempoMap) { if (p[0] <= beat) cur = p[1]; else break; }
        return cur;
    }
    private double beatToSample(double beat) {
        if (beat <= 0) return 0;
        if (tempoMap.isEmpty()) return beat * 60.0 / bpm * SR;
        double s = 0, prevB = 0, prevBpm = bpm;
        for (double[] p : tempoMap) {
            if (beat <= p[0]) break;
            s += (p[0] - prevB) * 60.0 / prevBpm * SR;
            prevB = p[0]; prevBpm = p[1];
        }
        return s + (beat - prevB) * 60.0 / prevBpm * SR;
    }
    private double sampleToBeat(int sample) {
        if (tempoMap.isEmpty()) return sample / (double) SR * bpm / 60.0;
        double s = 0, prevB = 0, prevBpm = bpm, target = sample;
        for (double[] p : tempoMap) {
            double seg = (p[0] - prevB) * 60.0 / prevBpm * SR;
            if (target <= s + seg) return prevB + (target - s) / (60.0 / prevBpm * SR);
            s += seg; prevB = p[0]; prevBpm = p[1];
        }
        return prevB + (target - s) / (60.0 / prevBpm * SR);
    }
    /* 速度曲线编辑：y ↔ BPM（60..220 映射标尺带） */
    private int tempoY(double val) {
        return RULER_H - 4 - (int) ((val - 60) / 160.0 * (RULER_H - 14));
    }
    private double tempoVal(int y) {
        return Math.max(60, Math.min(220, 60 + (RULER_H - 4 - y) / (double) (RULER_H - 14) * 160));
    }
    private void tempoMouse(MouseEvent e) {
        double beat = Math.max(0, Math.min(totalBeats - 0.01, Math.floor(roll.beatAt(e.getX()) * 2 + 0.5) / 2));
        for (double[] p : tempoMap) {
            int px = KEY_W + (int) (p[0] * cellW);
            int py = tempoY(p[1]);
            if (Math.abs(e.getX() - px) < 9 && Math.abs(e.getY() - py) < 12) {
                if (e.getButton() == MouseEvent.BUTTON3) {
                    pushUndo();
                    tempoMap.remove(p);
                    envSel.remove(p);
                    tempoDrag = null;
                    updateEnvSelButtons();
                    roll.repaint();
                } else if (e.isShiftDown()) {   /* Shift+点控制点：加入/移出批量选择 */
                    if (!envSel.remove(p)) envSel.add(p);
                    updateEnvSelButtons();
                    roll.repaint();
                } else tempoDrag = p;
                return;
            }
        }
        if (e.getButton() == MouseEvent.BUTTON3) {   /* 右键空白：清空批量选择 */
            clearEnvSel();
            roll.repaint();
            return;
        }
        /* 左键空白：记录按下起点；单击在释放时加点，拖动则进入框选 */
        envBatchPressX = e.getX(); envBatchPressY = e.getY();
        double v = tempoVal(e.getY());
        envSelA = new double[]{ beat, v };
        envSelB = new double[]{ beat, v };
        envBatchDragging = false;
    }

    /* ==================== 音轨列表 ==================== */
    private JPanel buildTrackList() {
        JPanel root = new JPanel(new BorderLayout(0, 4));
        root.setOpaque(false);
        JPanel head = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        head.setOpaque(false);
        JLabel title = new JLabel("音轨（6 轨上限）");
        title.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        title.setForeground(TEXT);
        head.add(title);
        /* 4.0 小4：快速隐藏非选中轨道（再点恢复显示全部） */
        JButton hideBtn = new JButton("隐藏其他");
        hideBtn.setMargin(new Insets(0, 4, 0, 4));
        hideBtn.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        darkButton(hideBtn);
        hideBtn.setToolTipText("快速隐藏非选中轨道：只显示当前选中轨（显示层，不影响播放/导出）；再点恢复全部");
        hideBtn.addActionListener(e -> {
            hideOthers = !hideOthers;
            hideBtn.setText(hideOthers ? "显示全部" : "隐藏其他");
            hideBtn.setForeground(hideOthers ? new Color(0xB6, 0xFF, 0x5C) : SUB);
            refreshTrackList();
            roll.repaint();
        });
        head.add(hideBtn);
        root.add(head, BorderLayout.NORTH);
        trackListPanel = new JPanel();
        trackListPanel.setLayout(new BoxLayout(trackListPanel, BoxLayout.Y_AXIS));
        trackListPanel.setBackground(BG);
        JScrollPane sp = new JScrollPane(trackListPanel);
        sp.setBorder(BorderFactory.createLineBorder(BG3));
        darkScroll(sp);   /* 3.0：深色滚动条 */
        sp.getViewport().setBackground(BG);
        sp.setPreferredSize(new Dimension(172, 400));
        root.add(sp, BorderLayout.CENTER);
        refreshTrackList();
        return root;
    }

    /** 刷新音轨面板（添加/删除/改名后） */
    /** 4.0 大1：同组轨道收集 */
    private java.util.List<Track> groupTracks(Track t) {
        java.util.List<Track> g = new java.util.ArrayList<>();
        if (t.group == null) return g;
        for (Track x : tracks) if (t.group.equals(x.group)) g.add(x);
        return g;
    }

    /** 4.0 大1：轨道分组弹出菜单（设置组名 / 本组静音 / 本组独奏 / 折叠 / 展开 / 移除分组） */
    private void showGroupMenu(JButton anchor, Track t) {
        JPopupMenu m = new JPopupMenu();
        m.setBackground(BG2);
        m.setBorder(BorderFactory.createLineBorder(LINE));
        java.awt.Font f = new Font("Microsoft YaHei", Font.PLAIN, 12);
        JMenuItem set = new JMenuItem(t.group == null ? "设置组名…" : "修改组名：" + t.group);
        set.setFont(f); set.setForeground(TEXT); set.setBackground(BG2);
        set.addActionListener(e -> {
            String v = JOptionPane.showInputDialog(ComposerPanel.this, "组名（同组轨道统一操作）：", t.group == null ? "" : t.group);
            if (v != null) { t.group = v.trim().isEmpty() ? null : v.trim(); refreshTrackList(); roll.repaint(); }
        });
        m.add(set);
        m.addSeparator();
        JMenuItem ms = new JMenuItem(t.group == null ? "本组静音（先设组名）" : "本组静音");
        ms.setFont(f); ms.setForeground(TEXT); ms.setBackground(BG2);
        ms.setEnabled(t.group != null);
        ms.addActionListener(e -> { for (Track x : groupTracks(t)) x.mute = true; refreshTrackList(); roll.repaint(); });
        m.add(ms);
        JMenuItem so = new JMenuItem(t.group == null ? "本组独奏（先设组名）" : "本组独奏");
        so.setFont(f); so.setForeground(TEXT); so.setBackground(BG2);
        so.setEnabled(t.group != null);
        so.addActionListener(e -> {
            for (Track x : tracks) x.solo = false;
            for (Track x : groupTracks(t)) x.solo = true;
            refreshTrackList(); roll.repaint();
        });
        m.add(so);
        JMenuItem fl = new JMenuItem(t.group == null ? "本组折叠（先设组名）" : "本组折叠");
        fl.setFont(f); fl.setForeground(TEXT); fl.setBackground(BG2);
        fl.setEnabled(t.group != null);
        fl.addActionListener(e -> { for (Track x : groupTracks(t)) x.collapsed = true; refreshTrackList(); });
        m.add(fl);
        JMenuItem un = new JMenuItem(t.group == null ? "本组展开（先设组名）" : "本组展开");
        un.setFont(f); un.setForeground(TEXT); un.setBackground(BG2);
        un.setEnabled(t.group != null);
        un.addActionListener(e -> { for (Track x : groupTracks(t)) x.collapsed = false; refreshTrackList(); });
        m.add(un);
        m.addSeparator();
        JMenuItem rm = new JMenuItem("移除本轨分组");
        rm.setFont(f); rm.setForeground(TEXT); rm.setBackground(BG2);
        rm.setEnabled(t.group != null);
        rm.addActionListener(e -> { t.group = null; refreshTrackList(); roll.repaint(); });
        m.add(rm);
        m.show(anchor, 0, anchor.getHeight());
    }

    private void refreshTrackList() {
        if (trackListPanel == null) return;
        trackListPanel.removeAll();
        if (mixStrip != null) mixStrip.repaint();   /* 4.0.3 底部混音带随轨道变更即时刷新 */
        for (int i = 0; i < tracks.size(); i++) {
            Track t = tracks.get(i);
            if (hideOthers && t != selTrack) continue;   /* 4.0 小4：快速隐藏非选中轨道 */
            JPanel row = new JPanel(new BorderLayout(4, 2));
            row.setBorder(new EmptyBorder(3, 4, 3, 4));
            boolean isSel = (t == selTrack);   /* 4.0.3：选中轨淡染轨道色 + 左色条（DAW 轨道选中惯例） */
            row.setBackground(isSel
                    ? new Color(t.color.getRed(), t.color.getGreen(), t.color.getBlue(), 30)
                    : (i % 2 == 0 ? BG2 : BG));
            JPanel colorBar = new JPanel();
            colorBar.setOpaque(true);
            colorBar.setPreferredSize(new Dimension(4, 0));
            colorBar.setBackground(isSel ? t.color : new Color(t.color.getRed(), t.color.getGreen(), t.color.getBlue(), 100));
            row.add(colorBar, BorderLayout.WEST);
            final int fi = i;
            JPanel top = new JPanel(new BorderLayout(4, 0));
            top.setOpaque(false);
            JPanel leftTag = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 0));
            leftTag.setOpaque(false);
            JButton fold = new JButton(t.collapsed ? "▼" : "▲");
            fold.setMargin(new Insets(0, 2, 0, 2));
            fold.setFont(new Font("Microsoft YaHei", Font.PLAIN, 8));
            darkButton(fold);
            fold.setToolTipText(t.collapsed ? "展开音轨详情" : "折叠音轨详情（只留轨道控制行）");
            fold.addActionListener(ev -> { t.collapsed = !t.collapsed; refreshTrackList(); });
            leftTag.add(fold);
            JLabel dot = new JLabel(circleIcon(t.color, 10));   /* 轨道色点：绘制圆形，避免 ● 字形渲染成方块 */
            dot.setToolTipText("双击更换轨道颜色");
            dot.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2) {
                        Color c = JColorChooser.showDialog(ComposerPanel.this, "轨道颜色：「" + t.name + "」", t.color);
                        if (c != null) { t.color = c; dot.setIcon(circleIcon(c, 10)); refreshTrackList(); roll.repaint(); }
                    }
                }
            });
            leftTag.add(dot);
            top.add(leftTag, BorderLayout.WEST);
            JTextField nameF = new JTextField(t.name);
            nameF.setBorder(null);
            nameF.setBackground(row.getBackground());
            nameF.setForeground(TEXT);
            nameF.setCaretColor(TEXT);
            nameF.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            nameF.addActionListener(e -> { t.name = nameF.getText().trim().isEmpty() ? ("音轨" + (fi + 1)) : nameF.getText().trim(); });
            top.add(nameF, BorderLayout.CENTER);            JButton fx = new JButton("效果");
            fx.setMargin(new Insets(0, 4, 0, 4));
            fx.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            darkButton(fx);
            fx.setToolTipText("插入效果器：EQ 低频/高频增益 + 延迟回声（播放和导出都生效）");
            fx.addActionListener(e -> showFxDialog(t));
            JPanel topRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
            topRight.setOpaque(false);
            /* 4.0 大1：轨道分组按钮（弹出菜单：设组名/本组静音/本组独奏/折叠/展开/移除） */
            JButton grp = new JButton("组");
            grp.setMargin(new Insets(0, 4, 0, 4));
            grp.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            darkButton(grp);
            grp.setToolTipText(t.group == null ? "轨道分组：设组名后，本组可统一静音/独奏/折叠" : "分组：" + t.group);
            grp.setForeground(t.group == null ? SUB : t.color);
            grp.addActionListener(e -> showGroupMenu(grp, t));
            topRight.add(grp);
            /* 4.0 小3：轨道备注按钮 */
            JButton nt = new JButton("注");
            nt.setMargin(new Insets(0, 4, 0, 4));
            nt.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            darkButton(nt);
            nt.setToolTipText(t.note == null ? "轨道备注：标记声部/录制信息" : "备注：" + t.note);
            nt.setForeground(t.note == null ? SUB : t.color);
            nt.addActionListener(e -> {
                String v = JOptionPane.showInputDialog(ComposerPanel.this, "轨道备注（标记声部/录制信息）：", t.note == null ? "" : t.note);
                if (v != null) { t.note = v.trim().isEmpty() ? null : v.trim(); refreshTrackList(); }
            });
            topRight.add(nt);
            topRight.add(fx);
            JButton del = new JButton("✕");
            del.setMargin(new Insets(0, 4, 0, 4));
            del.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            darkButton(del);
            del.setForeground(SUB);
            del.setToolTipText("删除该音轨");
            del.addActionListener(e -> {
                if (tracks.size() <= 1) { JOptionPane.showMessageDialog(ComposerPanel.this, "至少保留一条音轨", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
                tracks.remove(fi);
                if (selTrack == t) selTrack = tracks.get(0);
                refreshTrackList();
                roll.repaint();
            });
            topRight.add(del);
            top.add(topRight, BorderLayout.EAST);
            row.add(top, BorderLayout.NORTH);
            JPanel mid = new JPanel(new BorderLayout(0, 2));
            mid.setOpaque(false);
            if (!t.collapsed) {   /* 3.0 折叠：隐藏详情区（波形/音色/混响），只留轨道控制行 */
            if (t.audioFile != null) {
                JLabel audioTag = new JLabel("音频轨");
                audioTag.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                audioTag.setForeground(t.color);
                audioTag.setToolTipText(t.audioFile);
                mid.add(audioTag, BorderLayout.NORTH);
                if (t.wavePeaks == null) t.wavePeaks = loadWavePeaks(t.audioFile);
                final Track wt = t;
                JPanel wave = new JPanel() {
                    @Override protected void paintComponent(Graphics g) {
                        super.paintComponent(g);
                        int w = getWidth(), h = getHeight();
                        g.setColor(row.getBackground());
                        g.fillRect(0, 0, w, h);
                        if (wt.wavePeaks == null || wt.wavePeaks.length == 0) return;
                        g.setColor(wt.color);
                        int n = wt.wavePeaks.length;
                        int midY = h / 2;
                        for (int i = 0; i < w; i++) {
                            int idx = i * n / Math.max(1, w);
                            int v = Math.max(1, wt.wavePeaks[idx] * midY);
                            g.drawLine(i, midY - v, i, midY + v);
                        }
                    }
                };
                wave.setOpaque(false);
                wave.setPreferredSize(new Dimension(150, 22));
                wave.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
                mid.add(wave, BorderLayout.CENTER);
            } else {
                JComboBox<String> inst = new JComboBox<>(INST_NAMES);
                inst.setSelectedIndex(t.instrument);
                inst.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                darkCombo(inst);
                inst.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
                inst.addActionListener(e -> {
                    int idx = inst.getSelectedIndex();
                    t.instrument = idx;
                    if (idx == 17) {
                        JFileChooser fc2 = new JFileChooser(new java.io.File(System.getProperty("user.dir") + "\\recordings"));
                        fc2.setDialogTitle("选择 WAV 采样（乐器实录片段，基准音 A4=440Hz，按音高变速）");
                        fc2.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("WAV 采样 (*.wav)", "wav"));
                        if (fc2.showOpenDialog(ComposerPanel.this) == JFileChooser.APPROVE_OPTION) {
                            t.sampleFile = fc2.getSelectedFile().getAbsolutePath();
                            posLabel.setText("采样已加载：「" + t.name + "」 ← " + fc2.getSelectedFile().getName());
                        } else if (t.sampleFile == null) {
                            inst.setSelectedIndex(0);
                            t.instrument = 0;
                        }
                        roll.repaint();
                    }
                });
                mid.add(inst, BorderLayout.NORTH);
            }
            JPanel southStack = new JPanel();
            southStack.setOpaque(false);
            southStack.setLayout(new BoxLayout(southStack, BoxLayout.Y_AXIS));
            if (t.instrument == 17) {
                JLabel sl = new JLabel(t.sampleFile == null ? "采样：未加载" : "采样：" + new java.io.File(t.sampleFile).getName());
                sl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                sl.setForeground(SUB);
                sl.setToolTipText(t.sampleFile);
                sl.setAlignmentX(Component.LEFT_ALIGNMENT);
                southStack.add(sl);
            }
            /* 混响（仅音符轨；音量/声像/S/M 已由下方 3.0 轨道头控制行接管，避免重复控件） */
            JPanel panRev = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 0));
            panRev.setOpaque(false);
            panRev.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
            if (t.audioFile == null) {
                JLabel rl = new JLabel("混响");
                rl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                rl.setForeground(SUB);
                panRev.add(rl);
                JSlider revS = new JSlider(0, 100, (int) (t.reverb * 100));
                revS.setPreferredSize(new Dimension(50, 14));
                revS.setToolTipText("混响（0=干声，越大越有空间感）");
                darkSlider(revS);
                revS.addChangeListener(e -> t.reverb = revS.getValue() / 100.0);
                panRev.add(revS);
            }
            southStack.add(panRev);
            mid.add(southStack, BorderLayout.SOUTH);
            }   /* 折叠详情区结束 */
            row.add(mid, BorderLayout.CENTER);
            /* 3.0 轨道头专业控制行：静音 M / 独奏 S + 音量推子 + 声像旋钮（DAW 轨道头标准三件套） */
            JPanel ctrl = new JPanel(new BorderLayout(4, 0));
            ctrl.setOpaque(false);
            JPanel sm = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
            sm.setOpaque(false);
            JToggleButton mBtn = new JToggleButton("M", t.mute);
            miniToggle(mBtn);
            mBtn.setToolTipText("静音该音轨（播放/导出均生效）");
            JToggleButton sBtn = new JToggleButton("S", t.solo);
            miniToggle(sBtn);
            sBtn.setToolTipText("独奏：只听这一轨");
            mBtn.addActionListener(e -> {
                t.mute = mBtn.isSelected();
                if (t.mute && sBtn.isSelected()) { sBtn.setSelected(false); t.solo = false; }
                posLabel.setText((t.mute ? "已静音：" : "取消静音：") + t.name);
                roll.repaint();
            });
            sBtn.addActionListener(e -> {
                if (sBtn.isSelected()) {
                    t.solo = true;
                    for (Track x : tracks) if (x != t) x.solo = false;   /* 4.0 小4：快速独奏——只留这一轨 */
                } else {
                    t.solo = false;
                }
                if (t.solo && mBtn.isSelected()) { mBtn.setSelected(false); t.mute = false; }
                posLabel.setText((t.solo ? "独奏：" : "取消独奏：") + t.name);
                refreshTrackList();   /* 同步其它轨 S 按钮状态 */
                roll.repaint();
            });
            sm.add(mBtn); sm.add(sBtn);
            ctrl.add(sm, BorderLayout.WEST);
            JPanel volBox = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 0));
            volBox.setOpaque(false);
            final javax.swing.JSlider vol = new javax.swing.JSlider(0, 200,
                    Math.min(200, Math.max(0, (int) Math.round(t.volume * 100))));
            vol.setPreferredSize(new Dimension(54, 14));
            darkSlider(vol);
            vol.setToolTipText("轨道音量：0-200%（播放/导出生效）");
            final JLabel volLab = new JLabel(vol.getValue() + "%", SwingConstants.RIGHT);
            volLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
            volLab.setForeground(SUB);
            volLab.setPreferredSize(new Dimension(32, 12));
            vol.addChangeListener(e -> {
                t.volume = vol.getValue() / 100.0;
                volLab.setText(vol.getValue() + "%");
                roll.repaint();
            });
            volBox.add(vol); volBox.add(volLab);
            ctrl.add(volBox, BorderLayout.CENTER);
            Knob panK = new Knob();
            panK.setValue((t.pan + 1) / 2.0);
            panK.setDefaultValue(0.5);
            panK.setPreferredSize(new Dimension(26, 26));
            panK.setMaximumSize(new Dimension(26, 26));
            panK.setToolTipText("声像：左←→右（垂直拖拽/滚轮/双击居中）");
            panK.addChangeListener(e -> { t.pan = (panK.getValue() - 0.5) * 2.0; roll.repaint(); });
            ctrl.add(panK, BorderLayout.EAST);
            row.add(ctrl, BorderLayout.SOUTH);
            row.addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) {
                    if (e.isPopupTrigger()) {
                        selTrack = t;
                        showTrackMenu(t, e);
                        return;
                    }
                    selTrack = t;
                    refreshTrackList();      /* 重建：选中行自动应用高亮背景 + 左侧彩色条 */
                    roll.repaint();
                }
                @Override public void mouseReleased(MouseEvent e) {
                    if (e.isPopupTrigger()) {
                        selTrack = t;
                        showTrackMenu(t, e);
                    }
                }
            });
            if (selTrack == t) {
                /* 选中高亮：不用整行实心填充（避免大块亮色/白色块），改用主色细描边 + 左侧彩色条 */
                row.setBackground(BG2);
                row.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(Theme.C_ACCENT, 1),
                        BorderFactory.createCompoundBorder(
                                BorderFactory.createMatteBorder(0, 5, 0, 0, t.color),   /* 左侧彩色指示条 */
                                new EmptyBorder(3, 4, 3, 4))));
            } else {
                row.setBorder(new EmptyBorder(3, 4, 3, 4));
            }
            trackListPanel.add(row);
        }
        trackListPanel.revalidate();
        trackListPanel.repaint();
        updateToolStates();   /* 3.0 收尾：轨道内容变化后刷新导出/截图置灰 */
        /* 状态栏左侧：当前轨信息 */
        if (trackInfoLabel != null) {
            String info = "音轨：「" + selTrack.name + "」";
            if (selTrack.audioFile == null) info += " · 音色 " + INST_NAMES[selTrack.instrument];
            else info += " · 音频轨";
            trackInfoLabel.setText(info);
            trackInfoLabel.setForeground(selTrack.color);
        }
    }

    private void addTrack() {
        if (tracks.size() >= 6) { JOptionPane.showMessageDialog(this, "最多 6 条音轨", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
        pushUndo();
        Track t = new Track("音轨" + (tracks.size() + 1), 0, TRACK_COLORS[tracks.size() % TRACK_COLORS.length]);
        tracks.add(t);
        selTrack = t;
        refreshTrackList();
        roll.repaint();
    }

    /** C2 采样器：拖入 WAV → 自动生成采样音轨（instrument 17，音高映射琴键变速播放） */
    private void addSampleTrack(java.io.File f) {
        if (tracks.size() >= 6) { JOptionPane.showMessageDialog(this, "最多 6 条音轨", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
        pushUndo();
        String base = f.getName();
        if (base.toLowerCase().endsWith(".wav")) base = base.substring(0, base.length() - 4);
        Track t = new Track("采样 " + base, 17, TRACK_COLORS[tracks.size() % TRACK_COLORS.length]);
        t.sampleFile = f.getAbsolutePath();
        tracks.add(t);
        selTrack = t;
        refreshTrackList();
        roll.repaint();
        posLabel.setText("采样已加载：「" + t.name + "」← " + f.getName());
    }

    /** 4.0 采样器2.0 采样库面板：分类管理（鼓/乐器/人声/其他）+ 导入入库 + 一键加入编曲台 */
    private void openSamplerDialog() {
        final String[] cats = { "全部", "鼓", "乐器", "人声", "其他" };
        final String[] catDir = { "", "鼓", "乐器", "人声", "其他" };
        java.io.File lib = new java.io.File(System.getProperty("user.dir") + "\\samples");
        for (String c : new String[]{ "鼓", "乐器", "人声", "其他" }) new java.io.File(lib, c).mkdirs();

        final JDialog dlg = new JDialog(SwingUtilities.getWindowAncestor(this), "采样器 2.0 · 采样库", Dialog.ModalityType.MODELESS);
        dlg.setSize(760, 520);
        dlg.setLocationRelativeTo(SwingUtilities.getWindowAncestor(this));
        dlg.setBackground(BG2);
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBackground(BG2);
        root.setBorder(new EmptyBorder(14, 16, 12, 16));

        JTextArea tip = new JTextArea("采样库：WAV 采样按分类管理，双击/「加入编曲台」生成采样轨（A4=440 基准变速）。\n"
                + "采样轨右键 → 鼓点切片（自动瞬态检测）或 节拍网格切分 → 变成切片轨：每个切片占一个琴键（36 起），原速触发打节奏。\n"
                + "切片轨右键 → 切片映射编辑：批量移调 / 删除 / 重置映射。拖 WAV 进编曲台也能直接生成采样轨。");
        tip.setEditable(false); tip.setOpaque(false);
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        tip.setForeground(new Color(0xE6, 0xEC, 0xF2));
        tip.setLineWrap(true);
        root.add(tip, BorderLayout.NORTH);

        final javax.swing.DefaultListModel<String> catM = new javax.swing.DefaultListModel<>();
        for (String c : cats) catM.addElement(c);
        final javax.swing.JList<String> catList = new javax.swing.JList<>(catM);
        catList.setBackground(BG0);
        catList.setForeground(new Color(0xE6, 0xEC, 0xF2));
        catList.setBorder(BorderFactory.createLineBorder(BG3));
        catList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        catList.setSelectedIndex(0);
        catList.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);

        final javax.swing.DefaultListModel<String> fm = new javax.swing.DefaultListModel<>();
        final javax.swing.JList<String> fileList = new javax.swing.JList<>(fm);
        fileList.setBackground(BG0);
        fileList.setForeground(new Color(0xE6, 0xEC, 0xF2));
        fileList.setBorder(BorderFactory.createLineBorder(BG3));
        fileList.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        fileList.setSelectionMode(javax.swing.ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        final JLabel catLabel = new JLabel(" ");
        catLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        catLabel.setForeground(SUB);
        final Runnable refreshFiles = () -> {
            fm.clear();
            String c = catDir[catList.getSelectedIndex()];
            java.io.File dir = c.isEmpty() ? lib : new java.io.File(lib, c);
            java.io.File[] fs = dir.listFiles((d, n) -> n.toLowerCase().endsWith(".wav"));
            if (fs != null) {
                java.util.Arrays.sort(fs);
                for (java.io.File f : fs) fm.addElement(f.getName());
            }
            catLabel.setText("当前分类【" + cats[catList.getSelectedIndex()] + "】 " + fm.size() + " 个 WAV");
        };
        catList.addListSelectionListener(e -> refreshFiles.run());
        refreshFiles.run();

        JPanel left = new JPanel(new BorderLayout(0, 6));
        left.setOpaque(false);
        left.add(new JScrollPane(catList), BorderLayout.CENTER);
        left.setPreferredSize(new Dimension(110, 0));
        JPanel right = new JPanel(new BorderLayout(0, 6));
        right.setOpaque(false);
        right.add(catLabel, BorderLayout.NORTH);
        right.add(new JScrollPane(fileList), BorderLayout.CENTER);
        JPanel body = new JPanel(new BorderLayout(8, 0));
        body.setOpaque(false);
        body.add(left, BorderLayout.WEST);
        body.add(right, BorderLayout.CENTER);
        root.add(body, BorderLayout.CENTER);

        JButton imp = new JButton("导入到库…");
        darkButton(imp);
        imp.setToolTipText("选择 WAV 复制到当前分类目录（samples\\分类），长期留存");
        JButton add = new JButton("加入编曲台");
        darkButton(add);
        add.setToolTipText("把选中的采样加为编曲台采样轨（A4=440 基准变速播放）");
        JButton delLib = new JButton("删除库采样");
        darkButton(delLib);
        delLib.setToolTipText("从采样库目录删除选中文件（不影响已加入工程的采样轨）");
        JButton close = new JButton("关闭");
        darkButton(close);
        JPanel bt = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        bt.setOpaque(false);
        bt.add(imp); bt.add(add); bt.add(delLib); bt.add(close);
        root.add(bt, BorderLayout.SOUTH);

        imp.addActionListener(e -> {
            javax.swing.JFileChooser fc = new javax.swing.JFileChooser();
            fc.setDialogTitle("选择 WAV 采样（乐器实录 / 鼓采样 / 人声切片均可）");
            fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("WAV 采样 (*.wav)", "wav"));
            if (fc.showOpenDialog(dlg) == javax.swing.JFileChooser.APPROVE_OPTION) {
                String c = catDir[catList.getSelectedIndex()];
                java.io.File dst = (c.isEmpty() ? lib : new java.io.File(lib, c));
                try {
                    java.nio.file.Files.copy(fc.getSelectedFile().toPath(), new java.io.File(dst, fc.getSelectedFile().getName()).toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    refreshFiles.run();
                } catch (Exception ex) { JOptionPane.showMessageDialog(dlg, "导入失败：" + ex.getMessage(), "采样库", JOptionPane.ERROR_MESSAGE); }
            }
        });
        add.addActionListener(e -> {
            java.util.List<String> sel = fileList.getSelectedValuesList();
            if (sel.isEmpty()) { JOptionPane.showMessageDialog(dlg, "请先选择要加入的采样", "采样库", JOptionPane.INFORMATION_MESSAGE); return; }
            String c = catDir[catList.getSelectedIndex()];
            for (String name : sel) {
                java.io.File src = (c.isEmpty() ? lib : new java.io.File(lib, c));
                addSampleTrack(new java.io.File(src, name));
            }
        });
        delLib.addActionListener(e -> {
            java.util.List<String> sel = fileList.getSelectedValuesList();
            if (sel.isEmpty()) return;
            String c = catDir[catList.getSelectedIndex()];
            for (String name : sel) {
                java.io.File src = (c.isEmpty() ? lib : new java.io.File(lib, c));
                try { new java.io.File(src, name).delete(); } catch (Exception ignored) {}
            }
            refreshFiles.run();
        });
        close.addActionListener(e -> dlg.dispose());
        dlg.setContentPane(root);
        dlg.setVisible(true);
    }

    /* ==================== X2 快捷键自定义（v3.3）：加载/保存/设置面板/全局分派 ==================== */
    private void initHotkeys() {
        for (int i = 0; i < HK_ACTIONS.length; i++) hotkeys.put(HK_ACTIONS[i], HK_DEFAULTS[i]);
        try {
            File f = new File(HK_FILE);
            if (f.exists()) {
                String json = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                for (String a : HK_ACTIONS) {
                    if (o.has(a)) {
                        String v = o.get(a).getAsString();
                        if (KeyStroke.getKeyStroke(v) != null) hotkeys.put(a, v);
                    }
                }
            }
        } catch (Exception ignored) {}
        /* 全局按键分派：编曲台显示时才生效；输入框聚焦时屏蔽（打字不误触发）；设置面板捕获模式优先 */
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (!isShowing()) return false;
            if (e.getID() != KeyEvent.KEY_PRESSED) return false;
            int code = e.getKeyCode();
            if (code == KeyEvent.VK_UNDEFINED) return false;
            if (hkCapturing) {
                if (code == KeyEvent.VK_ESCAPE) { hkCapturing = false; hkCaptureAction = null; rebuildHkRows(); return true; }
                if (code == KeyEvent.VK_SHIFT || code == KeyEvent.VK_CONTROL || code == KeyEvent.VK_ALT
                        || code == KeyEvent.VK_META || code == KeyEvent.VK_WINDOWS) return true;   /* 只按修饰键不算，等组合 */
                applyCapturedKey(e);
                return true;
            }
            Component f = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            if (f instanceof javax.swing.text.JTextComponent) return false;   /* 文本输入框打字时屏蔽自定义快捷键 */
            String ks = KeyStroke.getKeyStroke(code, e.getModifiersEx()).toString();
            for (String a : HK_ACTIONS) {
                if (hotkeys.get(a).equals(ks)) { runHotkeyAction(a); return true; }
            }
            return false;
        });
    }

    private void saveHotkeys() {
        try {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            for (String a : HK_ACTIONS) o.addProperty(a, hotkeys.get(a));
            java.nio.file.Files.write(new File(HK_FILE).toPath(), o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private void runHotkeyAction(String a) {
        switch (a) {
            case "play":
                if (keyPlay) return;   /* 键盘弹奏模式：不抢走带 */
                if (playing) stopPlay(); else startPlay();
                break;
            case "addTrack": addTrack(); break;
            case "transcribe": transcribeFromFile(); break;
            case "undo": undo(); break;
            case "screenshot": saveScreenshot(); break;
        }
    }

    /** 快捷键 → 中文显示（Ctrl+Shift+S） */
    private static String fmtKey(String ks) {
        KeyStroke k = KeyStroke.getKeyStroke(ks);
        if (k == null) return ks;
        int m = k.getModifiers();
        StringBuilder sb = new StringBuilder();
        if ((m & KeyEvent.CTRL_DOWN_MASK) != 0) sb.append("Ctrl+");
        if ((m & KeyEvent.ALT_DOWN_MASK) != 0) sb.append("Alt+");
        if ((m & KeyEvent.SHIFT_DOWN_MASK) != 0) sb.append("Shift+");
        if ((m & KeyEvent.META_DOWN_MASK) != 0) sb.append("Meta+");
        int code = k.getKeyCode();
        String name = KeyEvent.getKeyText(code);
        if ("SPACE".equals(name)) sb.append("空格");
        else sb.append(name == null || name.isEmpty() ? String.valueOf((char) code) : name);
        return sb.toString();
    }

    /** 内置保留键冲突：无修饰字母（琴键/独奏）、固定编辑组合（Ctrl+C/V/X/Y/Q）、方向键/Del */
    private boolean conflictBuiltin(String ks) {
        KeyStroke k = KeyStroke.getKeyStroke(ks);
        if (k == null) return false;
        int m = k.getModifiers() & (KeyEvent.CTRL_DOWN_MASK | KeyEvent.ALT_DOWN_MASK | KeyEvent.SHIFT_DOWN_MASK | KeyEvent.META_DOWN_MASK);
        int code = k.getKeyCode();
        if (m == 0) {
            if ((code >= 'A' && code <= 'Z') || code == ';') return true;
            if (code == KeyEvent.VK_DELETE || code == KeyEvent.VK_UP || code == KeyEvent.VK_DOWN) return true;
        } else if (m == KeyEvent.CTRL_DOWN_MASK) {
            if (code == 'C' || code == 'V' || code == 'X' || code == 'Y' || code == 'Q') return true;
        }
        return false;
    }

    private int indexOfAction(String a) {
        for (int i = 0; i < HK_ACTIONS.length; i++) if (HK_ACTIONS[i].equals(a)) return i;
        return 0;
    }

    /** 设置面板捕获到的新键：冲突检测 → 保存 → 刷新 */
    private void applyCapturedKey(KeyEvent e) {
        String ks = KeyStroke.getKeyStroke(e.getKeyCode(), e.getModifiersEx()).toString();
        String action = hkCaptureAction;
        for (String a : HK_ACTIONS) {
            if (!a.equals(action) && hotkeys.get(a).equals(ks)) {
                JOptionPane.showMessageDialog(hkDialog, "「" + fmtKey(ks) + "」已分配给「" + HK_LABELS[indexOfAction(a)] + "」，请换一个快捷键。",
                        "快捷键冲突", JOptionPane.WARNING_MESSAGE);
                return;   /* 冲突不保存，保持原绑定 */
            }
        }
        if (conflictBuiltin(ks)) {
            JOptionPane.showMessageDialog(hkDialog, "「" + fmtKey(ks) + "」与编曲台内置功能冲突（编辑快捷键/琴键/独奏/方向键），请换一个。",
                    "快捷键冲突", JOptionPane.WARNING_MESSAGE);
            return;
        }
        hotkeys.put(action, ks);
        saveHotkeys();
        hkCapturing = false;
        hkCaptureAction = null;
        rebuildHkRows();
    }

    /** 深色快捷键设置面板 */
    private void showHotkeySettings() {
        if (hkDialog == null) {
            java.awt.Window owner = SwingUtilities.getWindowAncestor(this);
            hkDialog = new JDialog(owner, "快捷键设置 — 编曲台", java.awt.Dialog.ModalityType.MODELESS);
            hkDialog.setBackground(BG);
            JPanel root = new JPanel(new BorderLayout(0, 10));
            root.setBackground(BG);
            root.setBorder(new EmptyBorder(14, 16, 12, 16));
            JLabel title = new JLabel("自定义快捷键（编曲工作台内生效，输入框打字时自动屏蔽）");
            title.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            title.setForeground(SUB);
            root.add(title, BorderLayout.NORTH);
            hkRows = new JPanel();
            hkRows.setLayout(new javax.swing.BoxLayout(hkRows, javax.swing.BoxLayout.Y_AXIS));
            hkRows.setBackground(BG);
            JScrollPane sp = new JScrollPane(hkRows);
            sp.setBorder(BorderFactory.createLineBorder(BG3));
            sp.setPreferredSize(new Dimension(420, 0));
            sp.getViewport().setBackground(BG);
            darkScroll(sp);
            root.add(sp, BorderLayout.CENTER);
            JPanel bottom = new JPanel(new BorderLayout(6, 0));
            bottom.setOpaque(false);
            JButton resetBtn = new JButton("恢复默认快捷键");
            darkButton(resetBtn);
            resetBtn.setToolTipText("一键重置全部绑定为默认值（空格播放 / Ctrl+T 加轨 / Ctrl+P 扒谱 / Ctrl+Z 撤销 / Ctrl+Shift+S 截图）");
            resetBtn.addActionListener(e -> {
                for (int i = 0; i < HK_ACTIONS.length; i++) hotkeys.put(HK_ACTIONS[i], HK_DEFAULTS[i]);
                saveHotkeys();
                rebuildHkRows();
            });
            bottom.add(resetBtn, BorderLayout.WEST);
            JButton closeBtn = new JButton("关闭");
            darkButton(closeBtn);
            closeBtn.addActionListener(e -> hkDialog.setVisible(false));
            bottom.add(closeBtn, BorderLayout.EAST);
            root.add(bottom, BorderLayout.SOUTH);
            hkDialog.setContentPane(root);
            hkDialog.pack();
        }
        rebuildHkRows();
        hkDialog.setLocationRelativeTo(ownerWindowOrSelf());
        hkDialog.setVisible(true);
        hkDialog.toFront();
    }

    private java.awt.Window ownerWindowOrSelf() {
        java.awt.Window w = SwingUtilities.getWindowAncestor(this);
        return w != null ? w : SwingUtilities.getWindowAncestor(hkDialog);
    }

    /** 刷新设置面板行列表（5 行动作 + 当前键 + 修改按钮） */
    private void rebuildHkRows() {
        if (hkRows == null) return;
        hkRows.removeAll();
        for (int i = 0; i < HK_ACTIONS.length; i++) {
            final String action = HK_ACTIONS[i];
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setOpaque(false);
            row.setBorder(new EmptyBorder(6, 8, 6, 8));
            JLabel name = new JLabel(HK_LABELS[i]);
            name.setFont(new Font("Microsoft YaHei", Font.PLAIN, 13));
            name.setForeground(TEXT);
            row.add(name, BorderLayout.WEST);
            JLabel cur = new JLabel();
            cur.setFont(new Font("Consolas", Font.BOLD, 13));
            if (hkCapturing && action.equals(hkCaptureAction)) {
                cur.setForeground(GOLD);
                cur.setText("请按下新快捷键…（Esc 取消）");
            } else {
                cur.setForeground(GOLD);
                cur.setText(fmtKey(hotkeys.get(action)));
            }
            row.add(cur, BorderLayout.CENTER);
            JButton modBtn = new JButton("修改");
            darkButton(modBtn);
            modBtn.setToolTipText("点击后按下新的快捷键组合（需带 Ctrl/Alt/Shift 或功能键，避免与琴键冲突）");
            modBtn.addActionListener(e -> {
                hkCapturing = true;
                hkCaptureAction = action;
                rebuildHkRows();
            });
            row.add(modBtn, BorderLayout.EAST);
            hkRows.add(row);
            if (i < HK_ACTIONS.length - 1) {
                JSeparator sepLine = new JSeparator();
                sepLine.setForeground(LINE2);
                hkRows.add(sepLine);
            }
        }
        hkRows.revalidate();
        hkRows.repaint();
    }

    /* ==================== AI 自动扒谱（Basic Pitch） ==================== */
    private volatile boolean transcribing = false;

    /* ==================== 录音（麦克风 → WAV → 自动扒谱成「我的歌声」轨） ==================== */
    private volatile boolean recording = false;
    private javax.sound.sampled.TargetDataLine recLine;
    private java.io.ByteArrayOutputStream recBuf;
    private JToggleButton recordBtn;

    /** 探测可用的 Python 解释器（AppPaths 统一候选：ECHOREALM_PYTHON / 随包 python3147 / PATH） */
    private static String findPython() {
        String[] cands = AppPaths.pythonCandidates();
        for (String c : cands) {
            if ("python".equals(c) || "python3".equals(c)) return c;
            if (new File(c).exists()) return c;
        }
        return "python";
    }

    /** 探测 transcribe.py（程序目录 src\python → 工作目录 → 上级） */
    private static String findTranscribePy() {
        String[] cands = {
                AppPaths.script("transcribe.py"),
                System.getProperty("user.dir") + "\\src\\python\\transcribe.py",
                "..\\src\\python\\transcribe.py",
                "src\\python\\transcribe.py"};
        for (String c : cands) if (new File(c).exists()) return c;
        return cands[0];
    }

    private static String readAll(java.io.InputStream in) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } catch (Exception e) { return ""; }
    }

    /** 扒谱入口：选旋律 WAV → 后台调用 transcribe.py → MIDI 落轨 */
    private void transcribeFromFile() {
        if (transcribing) { JOptionPane.showMessageDialog(this, "正在扒谱中，请稍候…", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选择要扒谱的旋律 WAV（人声 / 乐器分离结果 / 录音）");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("WAV 音频 (*.wav)", "wav"));
        java.io.File defDir = new java.io.File(System.getProperty("user.dir"), "vocals");
        if (!defDir.exists()) defDir = new java.io.File(System.getProperty("user.dir"));
        fc.setCurrentDirectory(defDir);
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        final java.io.File wav = fc.getSelectedFile();
        transcribeFile(wav, "扒谱旋律", new Color(0x5C, 0xE0, 0xB0));
    }

    /** 通用扒谱：WAV → Basic Pitch → MIDI 落轨（音轨名/颜色可自定义；手动选歌与录音共用） */
    private void transcribeFile(final java.io.File wav, final String trackName, final Color trackColor) {
        if (!audio.player.MusicPlayerApp.AI_ENABLED) { JOptionPane.showMessageDialog(this, "AI 总开关已关闭（主界面顶栏「AI 开/关」），请先开启再扒谱", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
        if (transcribing) { JOptionPane.showMessageDialog(this, "正在扒谱中，请稍候…", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
        transcribing = true;
        showStatus("扒谱中（AI 识别旋律，约 30-90 秒）…", 0);
        new Thread(() -> {
            try {
                String py = findPython();
                String script = findTranscribePy();
                java.io.File midi = new java.io.File(System.getProperty("java.io.tmpdir"),
                        "transcribe_" + System.currentTimeMillis() + ".mid");
                Process p = new ProcessBuilder(py, script, "--in", wav.getAbsolutePath(), "--out", midi.getAbsolutePath())
                        .redirectErrorStream(true).start();
                String out = readAll(p.getInputStream());
                int code = p.waitFor();
                if (code != 0) {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                            "扒谱失败：\n" + out, "编曲台", JOptionPane.ERROR_MESSAGE));
                    return;
                }
                final java.io.File m = midi;
                SwingUtilities.invokeLater(() -> {
                    try { importMidi(m, wav, trackName, trackColor); } finally { m.delete(); }
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                        "扒谱异常：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE));
            } finally {
                transcribing = false;
                SwingUtilities.invokeLater(() -> showStatus("扒谱完成，已生成「" + trackName + "」音轨", 0));
            }
        }, "transcribe-worker").start();
    }

    /* ==================== 录音：麦克风 → WAV → 自动扒谱成「我的歌声」轨 ==================== */
    private void toggleRecord() {
        if (!recording) startRecord();
        else stopRecord();
    }
    private void startRecord() {
        try {
            javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false);
            javax.sound.sampled.DataLine.Info info = new javax.sound.sampled.DataLine.Info(javax.sound.sampled.TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                JOptionPane.showMessageDialog(this, "没有可用的麦克风录音设备（请检查麦克风/系统录音设置）", "编曲台", JOptionPane.WARNING_MESSAGE);
                return;
            }
            recLine = (javax.sound.sampled.TargetDataLine) AudioSystem.getLine(info);
            recLine.open(fmt);
            recLine.start();
            recBuf = new java.io.ByteArrayOutputStream();
            recording = true;
            recordBtn.setText("停止录音");
            recordBtn.putClientProperty("noAutoColor", Boolean.TRUE);   /* 豁免 darkButton 自动变色 */
            recordBtn.setBackground(new Color(0xC0, 0x33, 0x33));   /* 录音中：按钮变红 */
            recordBtn.setForeground(Color.WHITE);
            showStatus("录音中…对着麦克风唱歌，再点「停止录音」结束", 0);
            new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    while (recording) {
                        int n = recLine.read(buf, 0, buf.length);
                        if (n > 0) recBuf.write(buf, 0, n);
                    }
                } catch (Exception ignored) {}
            }, "record-worker").start();
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "录音启动失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }
    private void stopRecord() {
        recording = false;
        try { if (recLine != null) { recLine.stop(); recLine.close(); } } catch (Exception ignored) {}
        try {
            if (recBuf == null || recBuf.size() < 2000) {   /* <0.02 秒，视为空录 */
                recordBtn.setText("录音");
                recordBtn.putClientProperty("noAutoColor", null);
                recordBtn.setBackground(BG2);
                recordBtn.setForeground(TEXT);
                showStatus("录音太短，未保存", 1);
                return;
            }
            java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\recordings");
            dir.mkdirs();
            java.io.File wav = new java.io.File(dir,
                    "录音_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date()) + ".wav");
            byte[] data = recBuf.toByteArray();
            javax.sound.sampled.AudioInputStream ais = new javax.sound.sampled.AudioInputStream(
                    new java.io.ByteArrayInputStream(data),
                    new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false),
                    data.length / 2);
            AudioSystem.write(ais, javax.sound.sampled.AudioFileFormat.Type.WAVE, wav);
            recordBtn.setText("录音");
            recordBtn.putClientProperty("noAutoColor", null);
            recordBtn.setBackground(BG2);
            recordBtn.setForeground(TEXT);
            showStatus("录音已保存，正在扒谱成「我的歌声」音轨…", 0);
            transcribeFile(wav, "我的歌声", new Color(0xE0, 0x8A, 0xFF));   /* 紫色轨 */
        } catch (Exception ex) {
            recordBtn.setText("录音");
            recordBtn.putClientProperty("noAutoColor", null);
            recordBtn.setBackground(BG2);
            recordBtn.setForeground(TEXT);
            showStatus("录音保存失败：" + ex.getMessage(), 2);
        }
    }

    /** D2（v3.13 攒批期内）：打开多轨录音面板 */
    private void openMultiRecDialog() {
        MultiRecDialog dlg = new MultiRecDialog();
        dlg.setVisible(true);
    }

    /** 调音台 4.0：编曲工程专业调音工作台（每轨一通道条，音量推子/声像/EQ/静音独奏，播放与导出即时生效） */
    private void openTuningDialog() {
        if (tuningDialog == null || !tuningDialog.isDisplayable()) tuningDialog = new TuningConsoleDialog();
        tuningDialog.refreshChannels();
        tuningDialog.setVisible(true);
        tuningDialog.toFront();
    }

    class TuningConsoleDialog extends JDialog {
        JPanel chanPanel;
        JLabel masterL;
        JToggleButton playBtn2;
        JLabel hint;
        final javax.swing.Timer meterTimer = new javax.swing.Timer(120, e -> refreshMeters());
        /* 监听 A/B 对比 + 布局预设（小3 / 小5） */
        final TuneSnapshot snapA = new TuneSnapshot();
        final TuneSnapshot snapB = new TuneSnapshot();
        boolean curIsA = true;
        JLabel abState;

        /** 通道参数快照（监听 A/B 用）：按 tracks 顺序保存/应用 */
        class TuneSnapshot {
            final java.util.List<Object[]> rows = new java.util.ArrayList<>();
            void capture(java.util.List<Track> ts) {
                rows.clear();
                for (Track t : ts) rows.add(new Object[]{t.name, t.volume, t.pan, t.eqLow, t.eqHigh, t.delayMs, t.delayFb, t.reverb, t.mute, t.solo, t.color});
            }
            void apply(java.util.List<Track> ts) {
                for (int i = 0; i < ts.size() && i < rows.size(); i++) {
                    Object[] r = rows.get(i);
                    Track t = ts.get(i);
                    t.name = (String) r[0]; t.volume = (Double) r[1]; t.pan = (Double) r[2];
                    t.eqLow = (Double) r[3]; t.eqHigh = (Double) r[4]; t.delayMs = (Double) r[5];
                    t.delayFb = (Double) r[6]; t.reverb = (Double) r[7]; t.mute = (Boolean) r[8];
                    t.solo = (Boolean) r[9]; t.color = (Color) r[10];
                }
                refreshAllStrips();
                refreshTrackList();
                roll.repaint();
            }
        }

        TuningConsoleDialog() {
            super(SwingUtilities.getWindowAncestor(ComposerPanel.this), "调音台 4.0 — 编曲工程调音", ModalityType.MODELESS);
            setLayout(new BorderLayout());
            JPanel top = new JPanel(new BorderLayout());
            top.setBackground(BG2);
            JLabel title = new JLabel("调音台 4.0 —— 每轨：音量推子 / 声像 / EQ 低高 / 静音独奏，播放与导出即时生效");
            title.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            title.setForeground(TEXT);
            title.setBorder(BorderFactory.createEmptyBorder(8, 10, 4, 10));
            top.add(title, BorderLayout.NORTH);
            chanPanel = new JPanel();
            chanPanel.setLayout(new BoxLayout(chanPanel, BoxLayout.X_AXIS));
            chanPanel.setBackground(BG2);
            JScrollPane sp = new JScrollPane(chanPanel, JScrollPane.VERTICAL_SCROLLBAR_NEVER, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            sp.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
            sp.getViewport().setBackground(BG2);
            top.add(sp, BorderLayout.CENTER);
            add(top, BorderLayout.CENTER);
            /* 底部主控：播放联动 + 主输出电平 + 编组控制 + 关闭 */
            JPanel bottom = new JPanel();
            bottom.setLayout(new BoxLayout(bottom, BoxLayout.Y_AXIS));
            bottom.setBackground(BG2);
            JPanel b1 = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 5));
            b1.setBackground(BG2);
            playBtn2 = new JToggleButton("播放");
            darkButton(playBtn2);
            playBtn2.addActionListener(e -> { if (playBtn2.isSelected()) startPlay(); else stopPlay(); });
            b1.add(playBtn2);
            masterL = new JLabel("主输出电平 --.- dB");
            masterL.setFont(new Font("Consolas", Font.PLAIN, 11));
            masterL.setForeground(SUB);
            b1.add(masterL);
            /* 主输出推子（独立监听/主控总线）：播放总音量，0-150%，导出不受影响 */
            b1.add(new JLabel("主推子"));
            final VFader mVol = new VFader();
            mVol.setValue(1.0 / 1.5);
            mVol.setDefaultValue(1.0 / 1.5);
            mVol.setPreferredSize(new Dimension(20, 40));
            mVol.setToolTipText("主输出音量 0-150%（播放生效，导出不受影响）");
            mVol.addChangeListener(e -> masterGain = mVol.getValue() * 1.5);
            b1.add(mVol);
            JLabel mVolL = new JLabel("100%");
            mVolL.setFont(new Font("Consolas", Font.PLAIN, 9));
            mVolL.setForeground(DIM);
            b1.add(mVolL);
            JToggleButton mAll = new JToggleButton("输出静音", false);
            darkButton(mAll);
            mAll.setToolTipText("一键静音整个输出（播放与监听全部静音）");
            mAll.addActionListener(e -> { masterGain = mAll.isSelected() ? 0 : mVol.getValue() * 1.5; });
            b1.add(mAll);
            b1.add(new JLabel("　编组："));
            JToggleButton gMute = new JToggleButton("组静音", false);
            darkButton(gMute);
            gMute.setToolTipText("对选中的通道（点了「组」的）统一静音/解除");
            gMute.addActionListener(e -> {
                boolean on = gMute.isSelected();
                for (Component c : chanPanel.getComponents()) {
                    if (c instanceof ChanStrip) { ChanStrip cs = (ChanStrip) c; if (cs.groupSel.isSelected()) { cs.t.mute = on; } }
                }
            });
            b1.add(gMute);
            JToggleButton gSolo = new JToggleButton("组独奏", false);
            darkButton(gSolo);
            gSolo.setToolTipText("对选中的通道统一独奏/解除");
            gSolo.addActionListener(e -> {
                boolean on = gSolo.isSelected();
                for (Component c : chanPanel.getComponents()) {
                    if (c instanceof ChanStrip) { ChanStrip cs = (ChanStrip) c; if (cs.groupSel.isSelected()) { cs.t.solo = on; } }
                }
            });
            b1.add(gSolo);
            hint = new JLabel(" ");
            hint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            hint.setForeground(new Color(0x8A, 0x93, 0xA0));
            b1.add(hint);
            JButton closeBtn = new JButton("关闭");
            darkButton(closeBtn);
            closeBtn.addActionListener(e -> { meterTimer.stop(); dispose(); });
            b1.add(closeBtn);
            bottom.add(b1);
            JPanel b2 = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 3));
            b2.setBackground(BG2);
            JLabel gvL = new JLabel("组音量");
            gvL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            gvL.setForeground(DIM);
            b2.add(gvL);
            VFader gVol = new VFader();
            gVol.setValue(1.0 / 1.5);
            gVol.setDefaultValue(1.0 / 1.5);
            gVol.setPreferredSize(new Dimension(20, 40));
            gVol.setToolTipText("拖动：所有选中通道的音量统一设为该值（0-150%）");
            gVol.addChangeListener(e -> {
                double v = gVol.getValue() * 1.5;
                for (Component c : chanPanel.getComponents()) {
                    if (c instanceof ChanStrip) { ChanStrip cs = (ChanStrip) c; if (cs.groupSel.isSelected()) { cs.t.volume = v; cs.volFader.setValue(Math.min(1, v / 1.5)); } }
                }
            });
            b2.add(gVol);
            JLabel gTip = new JLabel("提示：推子/旋钮改动即写入工程，播放与导出立即生效；双击通道名可改名；「组」选中后可用组音量/组静音/组独奏批量控制");
            gTip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            gTip.setForeground(DIM);
            b2.add(gTip);
            bottom.add(b2);
            /* 监听 A/B 对比 + 布局预设（小3 / 小5） */
            JPanel b3 = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 3));
            b3.setBackground(BG2);
            b3.add(new JLabel("监听 A/B："));
            JButton memA = new JButton("记忆 A");
            darkButton(memA);
            memA.addActionListener(e -> { snapA.capture(tracks); curIsA = true; abState.setText("当前：A"); hint.setText("已记忆 A 组参数"); });
            b3.add(memA);
            JButton memB = new JButton("记忆 B");
            darkButton(memB);
            memB.addActionListener(e -> { snapB.capture(tracks); curIsA = false; abState.setText("当前：B"); hint.setText("已记忆 B 组参数"); });
            b3.add(memB);
            JButton abSwitch = new JButton("A ↔ B 切换");
            darkButton(abSwitch);
            abSwitch.addActionListener(e -> {
                TuneSnapshot other = curIsA ? snapB : snapA;
                if (other.rows.isEmpty()) { JOptionPane.showMessageDialog(TuningConsoleDialog.this, "另一组还没记忆参数，先点「记忆 A / 记忆 B」", "调音台", JOptionPane.INFORMATION_MESSAGE); return; }
                other.apply(tracks);
                curIsA = !curIsA;
                abState.setText("当前：" + (curIsA ? "A" : "B"));
                hint.setText("已切换到 " + (curIsA ? "A" : "B") + " 组");
            });
            b3.add(abSwitch);
            abState = new JLabel("当前：A");
            abState.setFont(new Font("Consolas", Font.PLAIN, 10));
            abState.setForeground(SUB);
            b3.add(abState);
            b3.add(new JLabel("　　"));
            JButton savePreset = new JButton("存布局预设");
            darkButton(savePreset);
            savePreset.addActionListener(e -> saveTunePreset());
            b3.add(savePreset);
            JButton loadPreset = new JButton("载布局预设");
            darkButton(loadPreset);
            loadPreset.addActionListener(e -> loadTunePreset());
            b3.add(loadPreset);
            bottom.add(b3);
            add(bottom, BorderLayout.SOUTH);
            pack();
            setSize(880, 415);
            setLocationRelativeTo(SwingUtilities.getWindowAncestor(ComposerPanel.this));
            addWindowListener(new java.awt.event.WindowAdapter() {
                public void windowClosed(java.awt.event.WindowEvent e) { meterTimer.stop(); }
            });
            meterTimer.start();
        }

        void refreshChannels() {
            chanPanel.removeAll();
            for (Track t : tracks) chanPanel.add(new ChanStrip(t));
            chanPanel.revalidate();
            chanPanel.repaint();
        }

        void refreshMeters() {
            double master = 0;
            for (int i = 0; i < chanPanel.getComponentCount(); i++) {
                Component c = chanPanel.getComponent(i);
                if (c instanceof ChanStrip) {
                    ChanStrip cs = (ChanStrip) c;
                    int idx = tracks.indexOf(cs.t);
                    double lv = (idx >= 0 && idx < trackLevels.length) ? trackLevels[idx] : 0;
                    cs.meter.setLevel(Math.min(1, lv * 4));
                    cs.meter.setPeak(Math.min(1, lv * 4));
                    if (lv > master) master = lv;
                }
            }
            double db = master <= 0.00001 ? -99 : 20 * Math.log10(master);
            masterL.setText(String.format("主输出电平 %5.1f dB", db));
            /* 4.0 调音台小4：主控过载告警（≥-0.5dBFS 红色警示，记录日志区） */
            if (db >= -0.5) {
                masterL.setForeground(new Color(0xE0, 0x6A, 0x6A));
                masterL.setText(masterL.getText() + "  ⚠ 过载");
                if (hint != null && !"OVERLOAD_LOCK".equals(hint.getText())) {
                    hint.setText("OVERLOAD_LOCK");
                }
            } else {
                masterL.setForeground(TEXT);
                if (hint != null && "OVERLOAD_LOCK".equals(hint.getText())) hint.setText("调音台 4.0：推子/旋钮改动即时生效，播放/导出一致");
            }
        }

        void refreshAllStrips() {
            for (Component c : chanPanel.getComponents()) if (c instanceof ChanStrip) ((ChanStrip) c).refresh();
        }

        void saveTunePreset() {
            String name = JOptionPane.showInputDialog(TuningConsoleDialog.this, "布局预设名称：", "预设_" + new java.text.SimpleDateFormat("HHmmss").format(new java.util.Date()));
            if (name == null || name.trim().isEmpty()) return;
            try {
                java.util.Map<String, com.google.gson.JsonArray> all = loadAllPresets();
                com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
                for (Track t : tracks) {
                    com.google.gson.JsonObject o = new com.google.gson.JsonObject();
                    o.addProperty("name", t.name); o.addProperty("volume", t.volume); o.addProperty("pan", t.pan);
                    o.addProperty("eqLow", t.eqLow); o.addProperty("eqHigh", t.eqHigh);
                    o.addProperty("delayMs", t.delayMs); o.addProperty("delayFb", t.delayFb); o.addProperty("reverb", t.reverb);
                    o.addProperty("mute", t.mute); o.addProperty("solo", t.solo);
                    o.addProperty("color", t.color.getRGB());
                    arr.add(o);
                }
                all.put(name, arr);
                com.google.gson.JsonObject out = new com.google.gson.JsonObject();
                for (java.util.Map.Entry<String, com.google.gson.JsonArray> en : all.entrySet()) out.add(en.getKey(), en.getValue());
                java.io.FileWriter w = new java.io.FileWriter(new java.io.File(System.getProperty("user.dir") + "\\tuning_presets.json"));
                w.write(new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(out));
                w.close();
                hint.setText("布局预设已保存：" + name);
            } catch (Exception ex) { hint.setText("预设保存失败：" + ex.getMessage()); }
        }

        java.util.Map<String, com.google.gson.JsonArray> loadAllPresets() {
            java.util.Map<String, com.google.gson.JsonArray> m = new java.util.LinkedHashMap<>();
            try {
                java.io.File pf = new java.io.File(System.getProperty("user.dir") + "\\tuning_presets.json");
                if (pf.exists()) {
                    com.google.gson.JsonObject root = new com.google.gson.JsonParser().parse(
                            new String(java.nio.file.Files.readAllBytes(pf.toPath()), "UTF-8")).getAsJsonObject();
                    for (String k : root.keySet()) m.put(k, root.getAsJsonArray(k));
                }
            } catch (Exception ignored) {}
            return m;
        }

        void loadTunePreset() {
            java.util.Map<String, com.google.gson.JsonArray> all = loadAllPresets();
            if (all.isEmpty()) { hint.setText("还没有布局预设，先点「存布局预设」"); return; }
            String[] names = all.keySet().toArray(new String[0]);
            String sel = (String) JOptionPane.showInputDialog(TuningConsoleDialog.this, "选择布局预设：", "载入预设",
                    JOptionPane.PLAIN_MESSAGE, null, names, names[0]);
            if (sel == null) return;
            try {
                com.google.gson.JsonArray arr = all.get(sel);
                for (int i = 0; i < tracks.size() && i < arr.size(); i++) {
                    com.google.gson.JsonObject o = arr.get(i).getAsJsonObject();
                    Track t = tracks.get(i);
                    t.name = o.get("name").getAsString(); t.volume = o.get("volume").getAsDouble();
                    t.pan = o.get("pan").getAsDouble(); t.eqLow = o.get("eqLow").getAsDouble();
                    t.eqHigh = o.get("eqHigh").getAsDouble(); t.delayMs = o.get("delayMs").getAsDouble();
                    t.delayFb = o.get("delayFb").getAsDouble(); t.reverb = o.get("reverb").getAsDouble();
                    t.mute = o.get("mute").getAsBoolean(); t.solo = o.get("solo").getAsBoolean();
                    if (o.has("color")) t.color = new Color(o.get("color").getAsInt());
                }
                refreshAllStrips();
                refreshTrackList();
                roll.repaint();
                hint.setText("已载入布局预设：" + sel);
            } catch (Exception ex) { hint.setText("预设载入失败：" + ex.getMessage()); }
        }

        /** 单通道条：组选 / 色点+名 / EQ低·EQ高·声像·延迟·回声·混响 / M·S / 电平表 / 音量推子 */
        class ChanStrip extends JPanel {
            final Track t;
            final LevelMeter meter = new LevelMeter();
            final VFader volFader = new VFader();
            final Knob panK = new Knob();
            final Knob eqLK = new Knob();
            final Knob eqHK = new Knob();
            final Knob delK = new Knob();
            final Knob fbK = new Knob();
            final Knob revK = new Knob();
            final JToggleButton mBtn = new JToggleButton();
            final JToggleButton sBtn = new JToggleButton();
            JToggleButton groupSel;
            ChanStrip(Track t) {
                this.t = t;
                setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
                setBackground(BG2);
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(new Color(0x2C, 0x36, 0x48)),
                        BorderFactory.createEmptyBorder(4, 6, 4, 6)));
                /* 顶部：组选 + 色点 + 名称（双击改名） */
                JPanel nmRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 2, 0));
                nmRow.setBackground(BG2);
                groupSel = new JToggleButton("组", false);
                darkButton(groupSel);
                groupSel.setFont(new Font("Microsoft YaHei", Font.BOLD, 9));
                groupSel.setToolTipText("加入编组：底部组推子/组静音/组独奏同时作用于所有选中通道");
                nmRow.add(groupSel);
                JLabel dot = new JLabel("●");
                dot.setForeground(t.color);
                nmRow.add(dot);
                JLabel nm = new JLabel(shortName2(t.name));
                nm.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                nm.setForeground(TEXT);
                nm.addMouseListener(new MouseAdapter() {
                    public void mouseClicked(MouseEvent e) {
                        if (e.getClickCount() == 2) {
                            String s = JOptionPane.showInputDialog(TuningConsoleDialog.this, "通道名称：", t.name);
                            if (s != null && !s.trim().isEmpty()) { t.name = s.trim(); nm.setText(shortName2(t.name)); refreshTrackList(); roll.repaint(); }
                        }
                    }
                });
                nmRow.add(nm);
                add(nmRow);
                /* 旋钮行1：EQ 低 / EQ 高 / 声像 */
                JPanel knRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 0));
                knRow.setBackground(BG2);
                knRow.add(eqKnob("低", -6, 6, t.eqLow, v -> t.eqLow = v, eqLK));
                knRow.add(eqKnob("高", -6, 6, t.eqHigh, v -> t.eqHigh = v, eqHK));
                panK.setValue((t.pan + 1) / 2.0);
                panK.setDefaultValue(0.5);
                panK.setPreferredSize(new Dimension(38, 38));
                panK.setToolTipText("声像 -100..+100");
                panK.addChangeListener(e -> t.pan = (panK.getValue() - 0.5) * 2.0);
                knRow.add(labelled(panK, "声像"));
                add(knRow);
                /* 旋钮行2（前级效果链）：延迟 / 回声 / 混响 */
                JPanel knRow2 = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 0));
                knRow2.setBackground(BG2);
                delK.setValue(t.delayMs / 500.0);
                delK.setDefaultValue(0);
                delK.setPreferredSize(new Dimension(38, 38));
                delK.setToolTipText("延迟回声时长 0-500ms");
                delK.addChangeListener(e -> t.delayMs = delK.getValue() * 500);
                knRow2.add(labelled(delK, "延迟"));
                fbK.setValue(t.delayFb / 0.6);
                fbK.setDefaultValue(0);
                fbK.setPreferredSize(new Dimension(38, 38));
                fbK.setToolTipText("回声反馈 0-0.6（尾音重复）");
                fbK.addChangeListener(e -> t.delayFb = fbK.getValue() * 0.6);
                knRow2.add(labelled(fbK, "回声"));
                revK.setValue(t.reverb);
                revK.setDefaultValue(0.15);
                revK.setPreferredSize(new Dimension(38, 38));
                revK.setToolTipText("混响 0-1");
                revK.addChangeListener(e -> t.reverb = revK.getValue());
                knRow2.add(labelled(revK, "混响"));
                add(knRow2);
                /* 静音 / 独奏 */
                JPanel msRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 2));
                msRow.setBackground(BG2);
                mBtn.setSelected(t.mute);
                mBtn.setText("M");
                darkButton(mBtn);
                mBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 10));
                mBtn.setToolTipText("静音");
                mBtn.addActionListener(e -> t.mute = mBtn.isSelected());
                msRow.add(mBtn);
                sBtn.setSelected(t.solo);
                sBtn.setText("S");
                darkButton(sBtn);
                sBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 10));
                sBtn.setToolTipText("独奏");
                sBtn.addActionListener(e -> t.solo = sBtn.isSelected());
                msRow.add(sBtn);
                add(msRow);
                /* 电平表 + 音量推子 */
                JPanel lvRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 0));
                lvRow.setBackground(BG2);
                meter.setPreferredSize(new Dimension(12, 90));
                lvRow.add(meter);
                volFader.setValue(Math.min(1, t.volume / 1.5));
                volFader.setDefaultValue(1.0 / 1.5);
                volFader.setPreferredSize(new Dimension(34, 90));
                volFader.setToolTipText("音量 0-150%");
                volFader.addChangeListener(e -> t.volume = volFader.getValue() * 1.5);
                lvRow.add(volFader);
                add(lvRow);
                JLabel volL = new JLabel((int) (t.volume * 100) + "%");
                volL.setFont(new Font("Consolas", Font.PLAIN, 9));
                volL.setForeground(DIM);
                volL.setAlignmentX(Component.CENTER_ALIGNMENT);
                add(volL);
            }
            /** 预设/A/B 切换后：把当前 Track 参数同步回控件 */
            void refresh() {
                volFader.setValue(Math.min(1, t.volume / 1.5));
                panK.setValue((t.pan + 1) / 2.0);
                eqLK.setValue((t.eqLow + 6) / 12.0);
                eqHK.setValue((t.eqHigh + 6) / 12.0);
                delK.setValue(t.delayMs / 500.0);
                fbK.setValue(t.delayFb / 0.6);
                revK.setValue(t.reverb);
                mBtn.setSelected(t.mute);
                sBtn.setSelected(t.solo);
            }
            private JPanel eqKnob(String label, int min, int max, double cur, java.util.function.DoubleConsumer apply, Knob k) {
                k.setValue((cur - min) / (double) (max - min));
                k.setDefaultValue((0 - min) / (double) (max - min));
                k.setPreferredSize(new Dimension(38, 38));
                k.setToolTipText("EQ " + label + " -6..+6 dB");
                k.addChangeListener(e -> apply.accept(min + k.getValue() * (max - min)));
                return labelled(k, label);
            }
            private JPanel labelled(JComponent c, String s) {
                JPanel p = new JPanel(new BorderLayout());
                p.setBackground(BG2);
                p.add(c, BorderLayout.CENTER);
                JLabel l = new JLabel(s, SwingConstants.CENTER);
                l.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                l.setForeground(DIM);
                p.add(l, BorderLayout.SOUTH);
                return p;
            }
        }
    }

    private static String shortName2(String n) { return n == null ? "" : (n.length() > 8 ? n.substring(0, 8) : n); }

    /** D2 多轨录音面板：多输入设备同时录音 + 每轨电平显示 + 监听 + 停止后生成多条音频轨 */
    class MultiRecDialog extends JDialog {
        final java.util.List<javax.sound.sampled.Mixer.Info> devs = new java.util.ArrayList<>();
        final java.util.List<JCheckBox> devChecks = new java.util.ArrayList<>();
        final java.util.List<JProgressBar> levelBars = new java.util.ArrayList<>();
        final java.util.List<RecJob> jobs = new java.util.ArrayList<>();
        final java.util.List<RecJob> chans = new java.util.ArrayList<>();   /* 调音台 4.0：通道（UI 占位） */
        final java.util.List<ChanMeter> meters = new java.util.ArrayList<>();
        final java.util.List<JLabel> valLabs = new java.util.ArrayList<>();
        JCheckBox moniBox;
        JToggleButton recBtn;
        JLabel hint;
        JTextArea clipLog;
        volatile boolean rec = false;
        final javax.swing.Timer levelTimer = new javax.swing.Timer(100, e -> updateLevels());

        class RecJob {
            javax.sound.sampled.TargetDataLine line;
            javax.sound.sampled.SourceDataLine mon;
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            volatile double peak = 0;
            volatile boolean done = false;
            javax.sound.sampled.Mixer.Info info;
            float sampleRate = 44100f;
            Thread th;
            /* 调音台 4.0：增益校准 / 相位 / 峰值保持 / RMS / 削波 */
            double gainDb = 0;
            volatile boolean phase = false;
            volatile double holdPeak = 0;
            volatile double rms = 0;
            volatile boolean clip = false;
            boolean clipLogged = false;
            double rmsAcc = 0; int rmsN = 0;
            String chanName = "";
            Color chanColor = null;
        }

        MultiRecDialog() {
            super(SwingUtilities.getWindowAncestor(ComposerPanel.this), "多轨录音", ModalityType.MODELESS);
            setLayout(new BorderLayout());
            JPanel top = new JPanel(new BorderLayout());
            top.setBackground(BG2);
            JLabel title = new JLabel("调音台 4.0 — 多轨录音：勾选输入设备，增益校准 · 相位翻转 · 峰值保持 · 过载监测");
            title.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
            title.setForeground(TEXT);
            title.setBorder(BorderFactory.createEmptyBorder(8, 10, 4, 10));
            top.add(title, BorderLayout.NORTH);
            JPanel listPanel = new JPanel();
            listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
            listPanel.setBackground(BG2);
            JLabel head = new JLabel("  录    ●  通道名        Φ   增益(-12~+12dB)       电平(参考线 -18dBFS)            峰值/RMS");
            head.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            head.setForeground(DIM);
            head.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
            listPanel.add(head);
            scanDevices();
            if (devs.isEmpty()) {
                JLabel no = new JLabel("未找到可用录音设备，请检查麦克风/系统录音设置");
                no.setForeground(new Color(0xE0, 0x6A, 0x6A));
                no.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
                listPanel.add(no);
            } else {
                for (int i = 0; i < devs.size(); i++) {
                    RecJob pre = new RecJob();
                    pre.info = devs.get(i);
                    pre.chanName = shortName(devs.get(i).getName());
                    pre.chanColor = TRACK_COLORS[i % TRACK_COLORS.length];
                    chans.add(pre);
                    JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 3));
                    row.setBackground(BG2);
                    JCheckBox cb = new JCheckBox("", i == 0);
                    cb.setToolTipText("勾选参与录音");
                    cb.setBackground(BG2);
                    row.add(cb);
                    devChecks.add(cb);
                    /* 色点（点击轮换通道颜色） */
                    JButton dot = new JButton("●");
                    dot.setForeground(pre.chanColor);
                    dot.setBackground(BG2);
                    dot.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
                    dot.setToolTipText("点击切换通道颜色");
                    dot.addActionListener(e -> {
                        int idx = 0;
                        for (int k = 0; k < TRACK_COLORS.length; k++) if (TRACK_COLORS[k].equals(pre.chanColor)) { idx = k; break; }
                        pre.chanColor = TRACK_COLORS[(idx + 1) % TRACK_COLORS.length];
                        dot.setForeground(pre.chanColor);
                    });
                    row.add(dot);
                    /* 名称（双击改名） */
                    JLabel nm = new JLabel(pre.chanName);
                    nm.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
                    nm.setForeground(TEXT);
                    nm.setToolTipText("双击修改通道名称");
                    nm.addMouseListener(new MouseAdapter() {
                        public void mouseClicked(MouseEvent e) {
                            if (e.getClickCount() == 2) {
                                String s = JOptionPane.showInputDialog(MultiRecDialog.this, "通道名称：", pre.chanName);
                                if (s != null && !s.trim().isEmpty()) { pre.chanName = s.trim(); nm.setText(pre.chanName); }
                            }
                        }
                    });
                    row.add(nm);
                    /* 相位一键翻转 */
                    JToggleButton ph = new JToggleButton("Φ", false);
                    ph.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
                    ph.setToolTipText("相位一键翻转（校正相位抵消）");
                    ph.setPreferredSize(new Dimension(30, 22));
                    darkButton(ph);
                    ph.addActionListener(e -> pre.phase = ph.isSelected());
                    row.add(ph);
                    /* 增益校准滑杆 -12 ~ +12 dB */
                    JSlider gs = new JSlider(-12, 12, 0);
                    gs.setPreferredSize(new Dimension(90, 16));
                    darkSlider(gs);
                    gs.setToolTipText("输入增益校准（-12 ~ +12 dB，参考 -18 dBFS）");
                    gs.addChangeListener(e -> pre.gainDb = gs.getValue());
                    row.add(gs);
                    /* 自绘电平条：-18dB 参考线 + 峰值保持 + CLIP 预警 */
                    ChanMeter meter = new ChanMeter(pre);
                    row.add(meter);
                    meters.add(meter);
                    /* 性能数值：峰值 / RMS dBFS */
                    JLabel val = new JLabel("PK --.- RM --.- dB");
                    val.setFont(new Font("Consolas", Font.PLAIN, 11));
                    val.setForeground(SUB);
                    val.setPreferredSize(new Dimension(150, 16));
                    valLabs.add(val);
                    row.add(val);
                    levelBars.add(null);
                    listPanel.add(row);
                }
            }
            JScrollPane sp = new JScrollPane(listPanel);
            sp.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
            sp.getViewport().setBackground(BG2);
            top.add(sp, BorderLayout.CENTER);
            add(top, BorderLayout.CENTER);
            /* 底部：监听 + 过载日志 + 开始/停止 + 复位保持 + 关闭 */
            JPanel bottom = new JPanel(new BorderLayout(8, 4));
            bottom.setBackground(BG2);
            JPanel b1 = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 6));
            b1.setBackground(BG2);
            moniBox = new JCheckBox("监听（边录边听）");
            moniBox.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            moniBox.setForeground(TEXT);
            moniBox.setBackground(BG2);
            b1.add(moniBox);
            recBtn = new JToggleButton("开始录音");
            darkButton(recBtn);
            recBtn.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
            recBtn.addActionListener(e -> toggleRec());
            b1.add(recBtn);
            JButton resetBtn = new JButton("复位峰值保持");
            darkButton(resetBtn);
            resetBtn.addActionListener(e -> {
                for (RecJob c : chans) { c.holdPeak = 0; c.clipLogged = false; c.clip = false; }
                for (ChanMeter m : meters) m.repaint();
                if (clipLog != null) clipLog.setText("");
            });
            b1.add(resetBtn);
            JButton closeBtn = new JButton("关闭");
            darkButton(closeBtn);
            closeBtn.addActionListener(e -> { if (rec) stopRec(); dispose(); });
            b1.add(closeBtn);
            hint = new JLabel(" ");
            hint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            hint.setForeground(new Color(0x8A, 0x93, 0xA0));
            b1.add(hint);
            bottom.add(b1, BorderLayout.NORTH);
            clipLog = new JTextArea(3, 60);
            clipLog.setEditable(false);
            clipLog.setFont(new Font("Consolas", Font.PLAIN, 11));
            clipLog.setBackground(new Color(0x18, 0x1E, 0x28));
            clipLog.setForeground(new Color(0xF0, 0x9A, 0x6E));
            clipLog.setBorder(BorderFactory.createTitledBorder(BorderFactory.createLineBorder(new Color(0x30, 0x38, 0x44)), "过载记录（削波自动标记时间点）",
                    javax.swing.border.TitledBorder.LEFT, javax.swing.border.TitledBorder.TOP,
                    new Font("Microsoft YaHei", Font.PLAIN, 10), DIM));
            clipLog.setPreferredSize(new Dimension(0, 64));
            bottom.add(new JScrollPane(clipLog), BorderLayout.CENTER);
            add(bottom, BorderLayout.SOUTH);
            pack();
            setSize(760, Math.min(430, 210 + devs.size() * 36));
            setLocationRelativeTo(SwingUtilities.getWindowAncestor(ComposerPanel.this));
            addWindowListener(new java.awt.event.WindowAdapter() {
                public void windowClosing(java.awt.event.WindowEvent e) { if (rec) stopRec(); }
            });
        }

        /** 调音台 4.0：自绘电平条（-18dB 参考线 + 峰值保持刻度 + CLIP 红色顶段） */
        class ChanMeter extends JComponent {
            final RecJob job;
            ChanMeter(RecJob job) { this.job = job; setPreferredSize(new Dimension(170, 16)); setOpaque(false); }
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                int w = getWidth(), h = getHeight();
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(new Color(0x20, 0x26, 0x30));
                g2.fillRoundRect(0, 0, w - 1, h - 1, 6, 6);
                double pk = Math.min(1.0, job.peak * 1.2);
                if (pk > 0.001) {
                    g2.setColor(job.chanColor == null ? new Color(0x4A, 0xE0, 0x8A) : job.chanColor);
                    g2.fillRoundRect(0, 0, Math.max(2, (int) (pk * w)), h - 1, 6, 6);
                }
                /* -18 dBFS 参考线 */
                double ref = Math.pow(10.0, -18.0 / 20.0) * 1.2;
                int rx = (int) (ref * w);
                g2.setColor(new Color(0xFF, 0xFF, 0xFF, 70));
                g2.drawLine(rx, 2, rx, h - 3);
                /* 峰值保持刻度 */
                if (job.holdPeak > 0) {
                    int hx = (int) (Math.min(1.0, job.holdPeak * 1.2) * w);
                    g2.setColor(new Color(0xFF, 0xC9, 0x6B));
                    g2.drawLine(hx, 0, hx, h - 1);
                }
                /* CLIP 红色顶段 */
                if (job.clip || pk > 0.99) {
                    g2.setColor(new Color(0xF0, 0x6E, 0x6E));
                    g2.fillRect((int) (0.96 * w), 0, w - (int) (0.96 * w), h - 1);
                }
                g2.dispose();
            }
        }

        private String shortName(String n) {
            int cut = n.indexOf("(id=");
            return cut > 0 ? n.substring(0, cut).trim() : n;
        }

        /** 枚举可用输入设备（44100 或 48000、16bit、单声道 TargetDataLine） */
        private void scanDevices() {
            for (javax.sound.sampled.Mixer.Info mi : AudioSystem.getMixerInfo()) {
                try {
                    javax.sound.sampled.Mixer mx = AudioSystem.getMixer(mi);
                    javax.sound.sampled.DataLine.Info di = new javax.sound.sampled.DataLine.Info(
                            javax.sound.sampled.TargetDataLine.class, new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false));
                    if (mx.isLineSupported(di)) { devs.add(mi); continue; }
                    javax.sound.sampled.DataLine.Info di2 = new javax.sound.sampled.DataLine.Info(
                            javax.sound.sampled.TargetDataLine.class, new javax.sound.sampled.AudioFormat(48000f, 16, 1, true, false));
                    if (mx.isLineSupported(di2)) devs.add(mi);
                } catch (Exception ignored) {}
            }
            if (devs.isEmpty()) {
                /* 兼容：部分 Mixer 不暴露 isLineSupported，直接尝试取默认 TargetDataLine */
                try {
                    javax.sound.sampled.DataLine.Info di = new javax.sound.sampled.DataLine.Info(
                            javax.sound.sampled.TargetDataLine.class, new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false));
                    if (AudioSystem.getLine(di) != null) devs.add(AudioSystem.getMixerInfo()[0]);
                } catch (Exception ignored) {}
            }
        }

        private void toggleRec() {
            if (!rec) startRec();
            else stopRec();
        }

        private void startRec() {
            int sel = 0;
            for (int i = 0; i < devChecks.size(); i++) if (devChecks.get(i).isSelected()) sel++;
            if (sel == 0) { hint.setText("请至少勾选一个输入设备"); return; }
            jobs.clear();
            for (int i = 0; i < devs.size(); i++) {
                if (!devChecks.get(i).isSelected()) continue;
                try {
                    javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false);
                    javax.sound.sampled.DataLine.Info di = new javax.sound.sampled.DataLine.Info(javax.sound.sampled.TargetDataLine.class, fmt);
                    javax.sound.sampled.Mixer mx = AudioSystem.getMixer(devs.get(i));
                    if (!mx.isLineSupported(di)) {
                        fmt = new javax.sound.sampled.AudioFormat(48000f, 16, 1, true, false);
                        di = new javax.sound.sampled.DataLine.Info(javax.sound.sampled.TargetDataLine.class, fmt);
                    }
                    javax.sound.sampled.TargetDataLine line = (javax.sound.sampled.TargetDataLine) mx.getLine(di);
                    line.open(fmt);
                    line.start();
                    RecJob job = new RecJob();
                    job.line = line;
                    job.info = devs.get(i);
                    job.sampleRate = fmt.getSampleRate();
                    if (moniBox.isSelected()) {
                        javax.sound.sampled.AudioFormat of = new javax.sound.sampled.AudioFormat(44100f, 16, 2, true, false);
                        javax.sound.sampled.SourceDataLine sl = (javax.sound.sampled.SourceDataLine) AudioSystem.getLine(
                                new javax.sound.sampled.DataLine.Info(javax.sound.sampled.SourceDataLine.class, of));
                        sl.open(of);
                        sl.start();
                        job.mon = sl;
                    }
                    jobs.add(job);
                    job.th = new Thread(() -> readLoop(job), "multi-rec-" + i);
                    job.th.start();
                } catch (Exception ex) {
                    hint.setText("设备打开失败：" + ex.getMessage());
                }
            }
            if (jobs.isEmpty()) return;
            rec = true;
            recBtn.setText("停止录音");
            recBtn.setBackground(new Color(0xC0, 0x33, 0x33));
            recBtn.setForeground(Color.WHITE);
            hint.setText("录音中…共 " + jobs.size() + " 轨同时录制");
            levelTimer.start();
        }

        /** 读线程：采集 → 增益/相位处理 → 缓存 → 电平/RMS/削波 → （可选）监听转发 */
        private void readLoop(RecJob job) {
            byte[] buf = new byte[4096];
            try {
                while (rec) {
                    int n = job.line.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    /* 调音台 4.0：增益校准 + 相位翻转（作用于样本，削波钳制） */
                    double g = Math.pow(10.0, job.gainDb / 20.0) * (job.phase ? -1 : 1);
                    if (g != 1.0) {
                        for (int i = 0; i + 1 < n; i += 2) {
                            short s = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                            double v = s / 32768.0 * g;
                            if (v > 1.0) v = 1.0; else if (v < -1.0) v = -1.0;
                            short o = (short) (v * 32767);
                            buf[i] = (byte) (o & 0xFF); buf[i + 1] = (byte) ((o >> 8) & 0xFF);
                        }
                    }
                    job.buf.write(buf, 0, n);
                    double pk = 0; double acc = 0; int cnt = 0;
                    for (int i = 0; i + 1 < n; i += 2) {
                        short s = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                        double a = Math.abs(s / 32768.0);
                        if (a > pk) pk = a;
                        acc += a * a; cnt++;
                        if (a >= 0.99) job.clip = true;
                    }
                    job.peak = pk;
                    job.rmsAcc += acc; job.rmsN += cnt;
                    if (job.rmsN >= 22050) { job.rms = Math.sqrt(job.rmsAcc / job.rmsN); job.rmsAcc = 0; job.rmsN = 0; }
                    if (pk > job.holdPeak) job.holdPeak = pk;
                    if (job.mon != null) {
                        byte[] out = new byte[n * 2];
                        for (int i = 0; i < n; i += 2) {
                            out[i * 2] = buf[i]; out[i * 2 + 1] = buf[i + 1];
                            out[i * 2 + 2] = buf[i]; out[i * 2 + 3] = buf[i + 1];
                        }
                        job.mon.write(out, 0, out.length);
                    }
                }
            } catch (Exception ignored) {}
            job.done = true;
        }

        double db20(double a) { return a <= 0.00001 ? -99.0 : 20 * Math.log10(a); }

        private void updateLevels() {
            for (int i = 0; i < chans.size(); i++) {
                RecJob pre = chans.get(i);
                RecJob j = null;
                for (RecJob r : jobs) if (r.info == pre.info) { j = r; break; }
                if (j == null) {
                    pre.peak = 0; pre.rms = 0;
                    meters.get(i).repaint();
                    valLabs.get(i).setText("PK --.- RM --.- dB");
                    continue;
                }
                pre.peak = j.peak; pre.rms = j.rms;
                if (j.holdPeak > pre.holdPeak) pre.holdPeak = j.holdPeak;
                if (j.clip) pre.clip = true;
                if (j.clip && !pre.clipLogged) {
                    pre.clipLogged = true;
                    String ts = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
                    clipLog.append("[" + ts + "] " + pre.chanName + " 过载（削波）\n");
                    clipLog.setCaretPosition(clipLog.getDocument().getLength());
                }
                meters.get(i).repaint();
                valLabs.get(i).setText(String.format("PK %5.1f RM %5.1f dB", db20(j.peak), db20(j.rms)));
            }
        }

        private void stopRec() {
            rec = false;
            levelTimer.stop();
            /* 先停线程再关设备，避免丢尾帧 */
            for (RecJob j : jobs) {
                try { if (j.th != null) j.th.join(1200); } catch (Exception ignored) {}
                try { if (j.line != null) { j.line.stop(); j.line.close(); } } catch (Exception ignored) {}
                try { if (j.mon != null) { j.mon.stop(); j.mon.close(); } } catch (Exception ignored) {}
            }
            recBtn.setText("开始录音");
            recBtn.setBackground(BG2);
            recBtn.setForeground(TEXT);
            java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\recordings");
            dir.mkdirs();
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
            int saved = 0;
            for (int i = 0; i < jobs.size(); i++) {
                RecJob j = jobs.get(i);
                if (j.buf.size() < 2000) continue;
                try {
                    java.io.File wav = new java.io.File(dir, "多轨_" + stamp + "_" + (i + 1) + ".wav");
                    byte[] data = j.buf.toByteArray();
                    javax.sound.sampled.AudioInputStream ais = new javax.sound.sampled.AudioInputStream(
                            new java.io.ByteArrayInputStream(data),
                            new javax.sound.sampled.AudioFormat(j.sampleRate, 16, 1, true, false),
                            data.length / 2);
                    AudioSystem.write(ais, javax.sound.sampled.AudioFileFormat.Type.WAVE, wav);
                    double secs = data.length / 2.0 / j.sampleRate;
                    String devName = shortName(j.info.getName());
                    String cName = devName; Color cColor = TRACK_COLORS[i % TRACK_COLORS.length];
                    for (RecJob c : chans) if (c.info == j.info) { cName = c.chanName; cColor = c.chanColor; break; }
                    addRecTrack(wav, cName, secs, cColor);
                    saved++;
                } catch (Exception ignored) {}
            }
            hint.setText(saved > 0 ? "已保存 " + saved + " 条录音并生成音频轨" : "录音太短，未保存");
            jobs.clear();
        }

        /** 把录音 WAV 直接生成音频轨（复用 addAudioTrack 的轨道生成逻辑，不弹文件框）；沿用通道命名与配色 */
        private void addRecTrack(java.io.File wav, String name, double secs, Color trackColor) {
            pushUndo();
            Track t = new Track(name, 0, trackColor);
            t.audioFile = wav.getAbsolutePath();
            t.audioStart = 0;
            tracks.add(t);
            selTrack = t;
            int needBeats = Math.max((int) totalBeats, (int) Math.ceil(secs * bpm / 60.0 / 8.0) * 8);
            if (needBeats > 2048) needBeats = 2048;
            if (needBeats > totalBeats) {
                totalBeats = needBeats;
                roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
                roll.revalidate();
            }
            refreshTrackList();
            roll.repaint();
        }
    }

    /** 解析 MIDI 并落为新音轨「扒谱旋律」（自动扩展小节容量）——公开供播放器列表一键扒谱调用 */
    public void importMidi(java.io.File midi, java.io.File wavSrc) {
        importMidi(midi, wavSrc, "扒谱旋律");
    }
    public void importMidi(java.io.File midi, java.io.File wavSrc, String trackName) {
        importMidi(midi, wavSrc, trackName, new Color(0x5C, 0xE0, 0xB0));
    }
    public void importMidi(java.io.File midi, java.io.File wavSrc, String trackName, Color trackColor) {
        importMidi(midi, wavSrc, trackName, trackColor, false);
    }
    /** quiet=true 时静默导入（不弹提示框），供「人声旋律」等一键导入使用；结果提示由调用方状态栏给出 */
    public void importMidi(java.io.File midi, java.io.File wavSrc, String trackName, Color trackColor, boolean quiet) {
        pushUndo();
        try {
            Sequence seq = MidiSystem.getSequence(midi);
            int ppq = Math.max(1, seq.getResolution());
            java.util.List<Note> notes = new ArrayList<>();
            for (javax.sound.midi.Track tk : seq.getTracks()) {
                long[] onTick = new long[128];
                java.util.Arrays.fill(onTick, -1);
                for (int i = 0; i < tk.size(); i++) {
                    MidiEvent ev = tk.get(i);
                    if (!(ev.getMessage() instanceof ShortMessage)) continue;
                    ShortMessage sm = (ShortMessage) ev.getMessage();
                    int cmd = sm.getCommand();
                    int pitch = sm.getData1();
                    int vel = sm.getData2();
                    if (pitch < 0 || pitch > 127) continue;
                    if (cmd == ShortMessage.NOTE_ON && vel > 0) {
                        onTick[pitch] = ev.getTick();
                    } else if (cmd == ShortMessage.NOTE_OFF || (cmd == ShortMessage.NOTE_ON && vel == 0)) {
                        if (onTick[pitch] >= 0) {
                            double s = onTick[pitch] / (double) ppq;
                            double e = ev.getTick() / (double) ppq;
                            if (e > s && e - s >= 0.12) {
                                int p = Math.max(BASE_MIDI, Math.min(BASE_MIDI + KEYS - 1, pitch));
                                notes.add(new Note(s, e - s, p));
                            }
                            onTick[pitch] = -1;
                        }
                    }
                }
            }
            notes.sort((a, b) -> Double.compare(a.start, b.start));
            if (notes.isEmpty()) { if (!quiet) JOptionPane.showMessageDialog(this, "未识别到有效音符（请确认音频是清晰的旋律声部）", "编曲台", JOptionPane.WARNING_MESSAGE); return; }
            /* 自动扩展小节容量（8 小节起，按需扩到上限 512 小节 2048 拍，覆盖完整歌曲） */
            double maxEnd = 0;
            for (Note n : notes) maxEnd = Math.max(maxEnd, n.start + n.dur);
            int needBeats = Math.max((int) totalBeats, (int) Math.ceil(maxEnd / 8.0) * 8);
            if (needBeats > 2048) needBeats = 2048;
            if (needBeats > totalBeats) {
                totalBeats = needBeats;
                roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
                roll.revalidate();
            }
            java.util.List<Note> kept = new ArrayList<>();
            for (Note n : notes) if (n.start < totalBeats) kept.add(n);
            /* 已存在同名扒谱轨 → 用新结果替换，避免重复堆积多条 */
            tracks.removeIf(x -> trackName.equals(x.name));
            Track t = new Track(trackName, 0, trackColor);
            t.notes.addAll(kept);
            tracks.add(t);
            selTrack = t;
            refreshTrackList();
            roll.repaint();
            String hint = wavSrc == null ? "" : "（源：" + wavSrc.getName() + "）";
            String clipped = notes.size() > kept.size() ? "，超长部分已截断" : "";
            if (!quiet) JOptionPane.showMessageDialog(this, "扒谱完成：识别 " + kept.size() + " 个音符" + clipped + "\n新音轨「扒谱旋律」已加入，可直接播放 / 改音 / 换音色。" + hint, "编曲台", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "MIDI 解析失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /* ==================== 智能和弦识别导入（chord_detect.py → JSON） ==================== */
    /** 和弦识别结果一键落轨：chord_detect.py 已按检出 BPM 把每个和弦对齐成拍（beat/dur_beats），
     *  直接铺根音+三音+五音（C3 区，卷帘可见）+ 记录和弦标签（渲染名称 / 低置信 ? / 点击试听）。 */
    public void importChords(java.util.List<DetectedChord> chords, File wavSrc) {
        if (chords == null || chords.isEmpty()) return;
        pushUndo();
        /* 已有同名识别轨 → 用新结果替换，避免重复堆积 */
        tracks.removeIf(x -> "和弦识别".equals(x.name));
        Track t = new Track("和弦识别", 3, TRACK_COLORS[5]);   /* 弦乐，紫色标识识别轨 */
        double end = 0;
        for (DetectedChord c : chords) {
            double b = Math.max(0, c.beat);
            double d = Math.max(1.0, c.dur_beats);
            int[] iv = chordIntervals(c.quality);
            int base = 48 + rootPc(c.root);                    /* C3 区起，卷帘可见可点 */
            for (int i : iv) {
                Note n = new Note(b, d, base + i);
                n.vel = c.low_conf ? 0.55 : 0.8;               /* 低置信块力度更轻，听感易辨 */
                t.notes.add(n);
            }
            t.chordBlocks.add(new ChordBlock(b, d, c.name, c.low_conf));
            end = Math.max(end, b + d);
        }
        /* 自动扩展小节容量（8 小节起） */
        int needBeats = Math.max((int) totalBeats, (int) Math.ceil(end / 4.0) * 4);
        if (needBeats < 8) needBeats = 8;
        if (needBeats > 2048) needBeats = 2048;
        if (needBeats > totalBeats) {
            totalBeats = needBeats;
            roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
            roll.revalidate();
        }
        t.notes.sort((a, b2) -> Double.compare(a.start, b2.start));
        tracks.add(t);
        selTrack = t;
        refreshTrackList();
        roll.repaint();
        int low = 0;
        for (ChordBlock cb : t.chordBlocks) if (cb.lowConf) low++;
        posLabel.setText("已导入 " + t.chordBlocks.size() + " 个和弦（" + (low > 0 ? low + " 个低置信已标记 ?，" : "") + "点和弦块可试听）");
    }

    /** 和弦根音名 → 音级 0-11（找不到按 C 处理） */
    private static int rootPc(String root) {
        String[] names = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        if (root == null) return 0;
        for (int i = 0; i < 12; i++) if (names[i].equals(root)) return i;
        return 0;
    }

    /** 和弦品质 → 相对根音的音程（铺音与试听共用；未知品质按大三和弦） */
    private static int[] chordIntervals(String quality) {
        if (quality == null) return new int[]{0, 4, 7};
        switch (quality) {
            case "min":   return new int[]{0, 3, 7};
            case "dim":   return new int[]{0, 3, 6};
            case "aug":   return new int[]{0, 4, 8};
            case "sus2":  return new int[]{0, 2, 7};
            case "sus4":  return new int[]{0, 5, 7};
            case "dom7":  return new int[]{0, 4, 7, 10};
            case "maj7":  return new int[]{0, 4, 7, 11};
            case "min7":  return new int[]{0, 3, 7, 10};
            case "maj":
            default:      return new int[]{0, 4, 7};
        }
    }

    /* ==================== 示例《晴天》 ==================== */
    /** 一键铺好周杰伦《晴天》8 小节（C 调 76BPM）：旋律 + 伴奏和弦 + 贝斯 + 鼓 */
    private void loadQingtian() {
        pushUndo();
        tracks.clear();
        roll.selected = null;
        roll.hover = null;
        tracks.add(new Track("旋律", 0, TRACK_COLORS[0]));
        tracks.add(new Track("伴奏", 3, TRACK_COLORS[1]));
        tracks.add(new Track("贝斯", 2, TRACK_COLORS[2]));
        tracks.add(new Track("鼓", 7, TRACK_COLORS[7]));
        /* 旋律：C 调简谱转 MIDI（C4=60），主歌 16 拍 + 副歌 16 拍 */
        double[][] mel = {
                {0, .5, 67}, {.5, .5, 69}, {1, .5, 72}, {1.5, .5, 71}, {2, 1, 69}, {3, 1, 67},
                {4, .5, 69}, {4.5, .5, 64}, {5, 1, 67}, {6, 1, 69}, {7, .5, 67}, {7.5, .5, 64},
                {8, 1, 62}, {9, 1, 64}, {10, 1, 67}, {11, 1, 69},
                {12, .5, 71}, {12.5, .5, 72}, {13, 1, 71}, {14, 1, 69}, {15, 1, 67},
                {16, .5, 67}, {16.5, .5, 69}, {17, .5, 72}, {17.5, .5, 71},
                {18, .5, 69}, {18.5, .5, 67}, {19, .5, 69}, {19.5, .5, 67},
                {20, .5, 64}, {20.5, .5, 67}, {21, 1, 69},
                {22, .5, 67}, {22.5, .5, 69}, {23, .5, 71}, {23.5, .5, 72},
                {24, .5, 71}, {24.5, .5, 69}, {25, .5, 67}, {25.5, .5, 69}, {26, 1, 67}, {27, 1, 64},
                {28, .5, 62}, {28.5, .5, 64}, {29, 2, 67}};
        for (double[] m : mel) tracks.get(0).notes.add(new Note(m[0], m[1], (int) m[2]));
        /* 伴奏：主歌 C G Am Em / 副歌 F G Em Am，每小节一个三和弦（C2 区，4 拍长） */
        int[][] ch = {
                {0, 36, 40, 43}, {4, 43, 47, 50}, {8, 45, 48, 52}, {12, 40, 43, 47},
                {16, 41, 45, 48}, {20, 43, 47, 50}, {24, 40, 43, 47}, {28, 45, 48, 52}};
        for (int[] c : ch) for (int i = 1; i < c.length; i++) tracks.get(1).notes.add(new Note(c[0], 4.0, c[i]));
        /* 贝斯：每小节根音 4 拍 */
        int[][] bs = {{0, 36}, {4, 43}, {8, 45}, {12, 40}, {16, 41}, {20, 43}, {24, 40}, {28, 45}};
        for (int[] b : bs) tracks.get(2).notes.add(new Note(b[0], 4.0, b[1]));
        /* 鼓：每拍一下 */
        for (int i = 0; i < 32; i++) tracks.get(3).notes.add(new Note(i, 0.5, 60));
        for (Track t : tracks) t.notes.sort((a, b) -> Double.compare(a.start, b.start));
        selTrack = tracks.get(0);
        bpm = 76;
        bpmBox.setSelectedItem("76");
        refreshTrackList();
        roll.repaint();
        JOptionPane.showMessageDialog(this, "已铺好《晴天》8 小节（C 调 76BPM）：\n旋律 / 伴奏 / 贝斯 / 鼓 四轨已填满，直接点播放！", "示例已加载", JOptionPane.INFORMATION_MESSAGE);
    }

    /* ==================== 一键自动伴奏 ==================== */
    /** 分析选中旋律轨 → 按每 4 拍（1 小节）推断和弦 → 生成「和弦 / 贝斯 / 鼓」三条伴奏轨 */
    private void autoAccompaniment() {
        Track mel = selTrack;
        if (mel == null || mel.audioFile != null || mel.notes.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先选中一条有音符的旋律轨（扒谱旋律 / 我的歌声等），再点「一键伴奏」", "一键伴奏", JOptionPane.WARNING_MESSAGE);
            return;
        }
        pushUndo();
        double end = 0;
        for (Note n : mel.notes) end = Math.max(end, n.start + n.dur);
        int beats = (int) Math.ceil(end / 4.0) * 4;
        if (beats < 8) beats = 8;
        if (beats > totalBeats) {
            totalBeats = beats;
            roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
            roll.revalidate();
        }
        /* 每 4 拍推断一个和弦：统计该段旋律音级，选命中得分最高的三和弦（大/小三） */
        int bars = beats / 4;
        int[] chords = new int[bars];                 /* 12*type + root, type 0=大 1=小 */
        int prevType = 0, prevRoot = 0;
        for (int b = 0; b < bars; b++) {
            int sBeat = b * 4;
            boolean[] pc = new boolean[12];
            for (Note n : mel.notes) if (n.start >= sBeat && n.start < sBeat + 4) pc[n.pitch % 12] = true;
            int bestRoot = 0, bestType = 0, bestScore = -1;
            for (int root = 0; root < 12; root++) {
                for (int type = 0; type < 2; type++) {
                    int[] tri = type == 0 ? new int[]{root, root + 4, root + 7} : new int[]{root, root + 3, root + 7};
                    int score = 0;
                    for (int t : tri) if (pc[t % 12]) score++;
                    if (score > bestScore) { bestScore = score; bestRoot = root; bestType = type; }
                }
            }
            /* 全空小节沿用上一个和弦 */
            if (bestScore <= 0) { bestRoot = prevRoot; bestType = prevType; }
            chords[b] = bestType * 12 + bestRoot;
            prevRoot = bestRoot; prevType = bestType;
        }
        /* 生成三条伴奏轨（替换同名旧轨，避免重复堆积） */
        tracks.removeIf(x -> "和弦".equals(x.name) || "贝斯".equals(x.name) || "鼓".equals(x.name));
        Track chord = new Track("和弦", 3, TRACK_COLORS[1]);   /* 弦乐，柔和铺底 */
        Track bass = new Track("贝斯", 2, TRACK_COLORS[2]);
        Track drum = new Track("鼓", 7, TRACK_COLORS[7]);
        for (int b = 0; b < bars; b++) {
            int type = chords[b] / 12, root = chords[b] % 12;
            int base = 36 + root;                              /* C2 区，低音铺底 */
            int[] tri = type == 0 ? new int[]{0, 4, 7} : new int[]{0, 3, 7};
            for (int i = 0; i < 3; i++) chord.notes.add(new Note(b * 4.0, 4.0, base + tri[i]));
            bass.notes.add(new Note(b * 4.0, 4.0, base));
            for (int i = 0; i < 4; i++) drum.notes.add(new Note(b * 4.0 + i, 0.5, 60));
        }
        tracks.add(chord);
        tracks.add(bass);
        tracks.add(drum);
        selTrack = chord;
        refreshTrackList();
        roll.repaint();
        JOptionPane.showMessageDialog(this,
                "已按旋律自动生成伴奏（" + bars + " 个和弦）：\n「和弦」铺底 / 「贝斯」跟根音 / 「鼓」打节奏\n直接点播放听效果，音色可自由切换！",
                "一键伴奏", JOptionPane.INFORMATION_MESSAGE);
    }

    /* ==================== 钢琴卷帘 ==================== */
    class PianoRoll extends JPanel {
        private double pressBeat = -1;
        private int pressPitch = -1;
        private boolean pressOnNote = false;
        private Note pressNote = null;
        private Note selected = null;   /* 点击选中的音符（白色描边高亮） */
        private Note hover = null;      /* 鼠标悬停的音符（弱描边提示） */
        private boolean rulerDrag = false;      /* 3.0 标尺拖拽：播放头跟随（平滑，不重启播放线程） */
        private boolean rulerDragLoop = false;  /* 3.0 循环开启时标尺拖拽：定义 loopA..loopB 区间 */

        PianoRoll() {
            setPreferredSize(new Dimension(cellW * (int) totalBeats + KEY_W + 24, KEYS * ROW_H + RULER_H + 16));
            setBackground(BG0);
            addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) {
                    if (e.getY() < RULER_H && e.getX() > KEY_W) {   /* 点击时间线 → 定位播放 / 循环开启时拖拽设区间 */
                        if (tempoEdit) { tempoMouse(e); return; }
                        if (loopPlay) {
                            double b = Math.max(0, Math.min(totalBeats, beatAt(e.getX())));
                            loopA = b; loopB = b;
                            rulerDragLoop = true;
                            repaint();
                            return;
                        }
                        rulerDrag = true;
                        seekTo(beatAt(e.getX()));
                        return;
                    }
                    if (tempoEdit) {   /* 速度曲线模式：按住拖动改 BPM，右键删点（网格区也接受） */
                        tempoMouse(e);
                        return;
                    }
                    if (envEdit && selTrack != null) {
                        /* 音量包络编辑：拖控制点 / 单击空白加点（释放时）/ 右键删点 / Shift+点=批量选择 / 拖空白=框选 */
                        double beat = beatAt(e.getX());
                        if (beat >= 0) {
                            boolean hitPoint = false;
                            for (double[] p : selTrack.volEnv) {
                                int px = KEY_W + (int) (p[0] * cellW);
                                int py = envY(p[1]);
                                if (Math.abs(e.getX() - px) < 8 && Math.abs(e.getY() - py) < 10) {
                                    hitPoint = true;
                                    if (e.getButton() == MouseEvent.BUTTON3) {
                                        pushUndo();
                                        selTrack.volEnv.remove(p);
                                        envSel.remove(p);
                                        envDragPoint = null;
                                        updateEnvSelButtons();
                                        roll.repaint();
                                    } else if (e.isShiftDown()) {   /* Shift+点控制点：加入/移出批量选择 */
                                        if (!envSel.remove(p)) envSel.add(p);
                                        updateEnvSelButtons();
                                        roll.repaint();
                                    } else envDragPoint = p;
                                    break;
                                }
                            }
                            if (hitPoint) return;
                            if (e.getButton() == MouseEvent.BUTTON3) {   /* 右键空白：清空批量选择 */
                                clearEnvSel();
                                roll.repaint();
                                return;
                            }
                            /* 左键空白：记录按下起点；单击在释放时加点，拖动则进入框选 */
                            envBatchPressX = e.getX(); envBatchPressY = e.getY();
                            double v = envVal(e.getY());
                            envSelA = new double[]{ beat, v };
                            envSelB = new double[]{ beat, v };
                            envBatchDragging = false;
                        }
                        return;
                    }
                    if (panEdit && selTrack != null) {
                        /* C1 声像自动化编辑：拖控制点 / 单击空白加点（释放时）/ 右键删点 / Shift+点=批量选择 / 拖空白=框选 */
                        double beat = beatAt(e.getX());
                        if (beat >= 0) {
                            boolean hitPoint = false;
                            for (double[] p : selTrack.panEnv) {
                                int px = KEY_W + (int) (p[0] * cellW);
                                int py = panY(p[1]);
                                if (Math.abs(e.getX() - px) < 8 && Math.abs(e.getY() - py) < 10) {
                                    hitPoint = true;
                                    if (e.getButton() == MouseEvent.BUTTON3) {
                                        pushUndo();
                                        selTrack.panEnv.remove(p);
                                        envSel.remove(p);
                                        envDragPoint = null;
                                        updateEnvSelButtons();
                                        roll.repaint();
                                    } else if (e.isShiftDown()) {   /* Shift+点控制点：加入/移出批量选择 */
                                        if (!envSel.remove(p)) envSel.add(p);
                                        updateEnvSelButtons();
                                        roll.repaint();
                                    } else envDragPoint = p;
                                    break;
                                }
                            }
                            if (hitPoint) return;
                            if (e.getButton() == MouseEvent.BUTTON3) {   /* 右键空白：清空批量选择 */
                                clearEnvSel();
                                roll.repaint();
                                return;
                            }
                            /* 左键空白：记录按下起点；单击在释放时加点，拖动则进入框选 */
                            envBatchPressX = e.getX(); envBatchPressY = e.getY();
                            double v = panVal(e.getY());
                            envSelA = new double[]{ beat, v };
                            envSelB = new double[]{ beat, v };
                            envBatchDragging = false;
                        }
                        return;
                    }
                    if (selTrack == null) return;
                    double beat = beatAt(e.getX());
                    int pitch = pitchAt(e.getY());
                    if (beat < 0 || beat >= totalBeats || pitch < 0) return;
                    /* D5 音频轨：卷帘上不创建音符（双击打开波形编辑器），点选仅选中整块 */
                    if (selTrack.audioFile != null) { selected = null; repaint(); return; }
                    if (e.getButton() == MouseEvent.BUTTON3) {
                        /* 和弦识别轨：右键点和弦块 → C3 和弦助手弹窗编辑该和弦（换根音/品质） */
                        Note hit = hitNote(beat, pitch);
                        if (hit != null && selTrack != null && !selTrack.chordBlocks.isEmpty()) {
                            editChordBlock(hit.start);
                            return;
                        }
                        /* 普通轨：右键删除命中的音符 */
                        if (hit != null) {
                            selTrack.notes.remove(hit);
                            if (selected == hit) selected = null;
                            repaint();
                        }
                        return;
                    }
                    Note hit = hitNote(beat, pitch);
                    if (editTool == 1) {   /* 3.0 擦除工具：左键直接删除音符 */
                        if (hit != null) {
                            pushUndo();
                            selTrack.notes.remove(hit);
                            if (selected == hit) selected = null;
                            repaint();
                        }
                        return;
                    }
                    if (hit != null) {
                        /* 点和弦识别轨的音符块 → 整块试听（所有和弦音同时发声） */
                        if (!selTrack.chordBlocks.isEmpty()) previewChordAt(hit.start);
                        pressOnNote = true;
                        pressNote = hit;
                        selected = hit;          /* 点击已有音符 → 选中高亮 */
                        repaint();
                    } else if (editTool == 2) {  /* 3.0 选择工具：空白点击仅取消选中 */
                        selected = null;
                        repaint();
                    } else if (chordToggle != null && chordToggle.isSelected()) {
                        placeChord((int) beat);
                    } else {
                        pressOnNote = false;
                        if (snap) beat = Math.round(beat * snapDiv) / (double) snapDiv;   /* 4.0：按网格密度吸附 */
                        pressBeat = beat;
                        pressPitch = pitch;
                        Note n = new Note(beat, 1.0, pitch);
                        selTrack.notes.add(n);
                        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
                        selected = n;            /* 新建音符 → 立即高亮 */
                        repaint();
                    }
                }
                @Override public void mouseReleased(MouseEvent e) {
                    rulerDrag = false;
                    rulerDragLoop = false;
                    envDragPoint = null;
                    tempoDrag = null;
                    if (envBatchPressX >= 0) {   /* 4.0 自动化批量：空白按下过——拖动过则结束框选，否则单击加点 */
                        if (envBatchDragging) {
                            refreshEnvSel();
                            envSelA = null; envSelB = null;
                            envBatchDragging = false;
                        } else {
                            double beat = Math.max(0, Math.min(totalBeats - 0.01, roll.beatAt(e.getX())));
                            if (tempoEdit) addTempoPoint(Math.floor(beat * 2 + 0.5) / 2, tempoVal(e.getY()));
                            else if (envEdit && selTrack != null) addVolPoint(beat, envVal(e.getY()));
                            else if (panEdit && selTrack != null) addPanPoint(beat, panVal(e.getY()));
                            envSelA = null; envSelB = null;
                        }
                        envBatchPressX = -1; envBatchPressY = -1;
                    }
                    if (pressOnNote && pressNote != null) {
                        /* 点击已有音符：若鼠标落在别处则移动它（简化：仅同轨移动） */
                        double beat = beatAt(e.getX());
                        int pitch = pitchAt(e.getY());
                        if (beat >= 0 && pitch >= 0 && (beat != pressNote.start || pitch != pressNote.pitch)) {
                            pressNote.start = Math.min(totalBeats - 0.5, Math.max(0, beat));
                            pressNote.pitch = pitch;
                            selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
                        }
                    }
                    pressOnNote = false;
                    pressNote = null;
                    pressBeat = -1;
                    repaint();
                }
            });
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override public void mouseDragged(MouseEvent e) {
                    if (rulerDragLoop) {   /* 拖循环区间：loopB 跟随，反向拖动自动交换 */
                        loopB = Math.max(0, Math.min(totalBeats, beatAt(e.getX())));
                        if (loopB < loopA) { double tmp = loopA; loopA = loopB; loopB = tmp; }
                        repaint();
                        return;
                    }
                    if (rulerDrag) {   /* 拖播放头：平滑跟随，只更新定位与显示，不重启播放线程 */
                        playPos = Math.max(0, Math.min(totalBeats - 0.5, beatAt(e.getX())));
                        if (transportTime != null) {
                            double sec = playPos * 60.0 / bpm;
                            int mm = (int) (sec / 60), ss = (int) (sec % 60), ff = (int) ((sec - (int) sec) * 100);
                            transportTime.setText(String.format("%02d:%02d.%02d · %d/%d 拍", mm, ss, ff, (int) playPos, (int) totalBeats));
                        }
                        posLabel.setText("定位到 " + String.format("%.1f", playPos) + " 拍");
                        roll.repaint();
                        return;
                    }
                    if (envDragPoint != null) {
                        envDragPoint[1] = panEdit ? panVal(e.getY()) : envVal(e.getY());
                        roll.repaint();
                        return;
                    }
                    if (tempoDrag != null) {
                        tempoDrag[1] = tempoVal(e.getY());
                        roll.repaint();
                        return;
                    }
                    /* 4.0 自动化批量：空白拖动超过 5px 进入框选，实时刷新选中集合 */
                    if (envBatchPressX >= 0 && (Math.abs(e.getX() - envBatchPressX) > 5 || Math.abs(e.getY() - envBatchPressY) > 5)) {
                        envBatchDragging = true;
                        double beat = Math.max(0, Math.min(totalBeats - 0.01, roll.beatAt(e.getX())));
                        if (tempoEdit) envSelB = new double[]{ beat, tempoVal(e.getY()) };
                        else if (panEdit) envSelB = new double[]{ beat, panVal(e.getY()) };
                        else envSelB = new double[]{ beat, envVal(e.getY()) };
                        refreshEnvSel();
                        roll.repaint();
                        return;
                    }
                    if (pressOnNote) return;
                    if (pressBeat >= 0) {
                        double b = beatAt(e.getX());
                        double len = Math.max(0.25, b - pressBeat);
                        Note last = selTrack.notes.get(selTrack.notes.size() - 1);
                        if (last.start == pressBeat && last.pitch == pressPitch) last.dur = len;
                        repaint();
                    }
                }
                @Override public void mouseMoved(MouseEvent e) {
                    /* 悬停音符提示 */
                    double b = beatAt(e.getX());
                    int p = pitchAt(e.getY());
                    Note h = null;
                    if (b >= 0 && b < totalBeats && p >= 0) h = hitNote(b, p);
                    if (h != hover) { hover = h; repaint(); }
                }
            });
            /* D5 音频轨：双击波形块打开精简波形编辑器 */
            addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() == 2 && selTrack != null && selTrack.audioFile != null) {
                        double b = beatAt(e.getX());
                        double durBeats = selTrack.audioDurS * bpm / 60.0;
                        if (b >= selTrack.audioStart - 0.3 && b <= selTrack.audioStart + durBeats + 0.3) {
                            openWaveEditor(selTrack);
                        }
                    }
                }
                @Override public void mouseExited(MouseEvent e) { if (hover != null) { hover = null; repaint(); } }   /* 4.0 悬浮信息气泡：离开面板清空 */
            });
            /* 3.0 横向缩放：Ctrl+滚轮 放大/缩小每拍宽度（24-160px），锁定后不被窗口自适应覆盖 */
            addMouseWheelListener(e -> {
                if (!e.isControlDown()) return;
                cellLocked = true;
                int rot = e.getWheelRotation();
                int nw = Math.max(24, Math.min(160, cellW + (rot > 0 ? -6 : 6)));
                if (nw != cellW) {
                    cellW = nw;
                    setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
                    revalidate();
                    repaint();
                    posLabel.setText("横向缩放 " + Math.round(100.0 * cellW / 40) + "%（Ctrl+滚轮）");
                }
                e.consume();
            });
        }

        private double beatAt(int x) {
            int gx = x - KEY_W;
            if (gx < 0) return -1;
            return gx / (double) cellW;
        }
        private int pitchAt(int y) {
            int key = (y - RULER_H) / ROW_H;
            if (key < 0 || key >= KEYS) return -1;
            return BASE_MIDI + (KEYS - 1 - key);
        }
        private Note hitNote(double beat, int pitch) {
            for (Note n : selTrack.notes) {
                if (n.pitch == pitch && beat >= n.start - 0.001 && beat < n.start + n.dur - 0.001) return n;
            }
            return null;
        }

        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int W = getWidth(), H = getHeight();
            g2.setColor(getBackground());
            g2.fillRect(0, 0, W, H);
            /* 顶部时间线标尺带（专业 DAW 风格：小节刻度 + 数字） */
            g2.setColor(BG2);
            g2.fillRect(0, 0, W, RULER_H);
            g2.setColor(LINE2);
            g2.drawLine(0, RULER_H, W, RULER_H);
            int gridLeft = KEY_W;
            g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            for (int beat = 0; beat <= totalBeats; beat++) {
                int x = gridLeft + (int) (beat * cellW);
                if (beat % 4 == 0) {
                    /* 小节刻度：粗刻度 + 小节号 */
                    g2.setColor(LINE2);
                    g2.fillRect(x - 1, RULER_H - 13, 3, 13);
                    g2.setColor(TEXT);
                    g2.drawString("" + (beat / 4 + 1), x + 4, RULER_H - 15);
                } else {
                    /* 拍刻度：细刻度 */
                    g2.setColor(LINE);
                    g2.drawLine(x, RULER_H - 6, x, RULER_H);
                }
            }
            /* 循环区间（走带「循环」开启时：标尺金色半透明条 + 描边，DAW 循环区惯例） */
            if (loopPlay && loopB > loopA) {
                int ax = gridLeft + (int) (loopA * cellW);
                int bx = gridLeft + (int) (loopB * cellW);
                g2.setColor(new Color(GOLD.getRed(), GOLD.getGreen(), GOLD.getBlue(), 38));
                g2.fillRect(ax, 1, bx - ax, RULER_H - 2);
                g2.setColor(new Color(GOLD.getRed(), GOLD.getGreen(), GOLD.getBlue(), 210));
                g2.drawRect(ax, 1, bx - ax - 1, RULER_H - 3);
            }
            /* 速度曲线（编辑模式开启时显示在标尺带：青色折线 + 控制点 + BPM 数值） */
            if (tempoEdit && !tempoMap.isEmpty()) {
                g2.setStroke(new BasicStroke(1.5f));
                int prevX = -1, prevY = -1;
                for (double[] p : tempoMap) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = tempoY(p[1]);
                    if (prevX >= 0) {
                        g2.setColor(new Color(0x4D, 0xD9, 0xFF, 210));
                        g2.drawLine(prevX, prevY, x, y);
                    }
                    prevX = x; prevY = y;
                }
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                for (double[] p : tempoMap) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = tempoY(p[1]);
                    boolean sel = envSel.contains(p);
                    g2.setColor(p == tempoDrag ? new Color(0xFF, 0xFF, 0xFF) : sel ? new Color(0xB6, 0xFF, 0x5C) : new Color(0x4D, 0xD9, 0xFF));
                    g2.fillOval(x - (sel ? 5 : 4), y - (sel ? 5 : 4), sel ? 10 : 8, sel ? 10 : 8);
                    if (sel) {   /* 选中点：亮绿外圈 */
                        g2.setColor(new Color(0xB6, 0xFF, 0x5C, 190));
                        g2.drawOval(x - 7, y - 7, 14, 14);
                    }
                    g2.setColor(new Color(0xCF, 0xE8, 0xFF));
                    g2.drawString("" + (int) p[1], x + 5, y + 3);
                }
                g2.setStroke(new BasicStroke(1.0f));
            }
            /* 钢琴键区 */
            g2.setColor(BG2);
            g2.fillRect(0, RULER_H, KEY_W, H - RULER_H);
            for (int k = 0; k < KEYS; k++) {
                int pitch = BASE_MIDI + (KEYS - 1 - k);
                int y = RULER_H + k * ROW_H;
                boolean black = isBlackKey(pitch);
                g2.setColor(black ? KEYB : KEYW);
                g2.fillRect(0, y, KEY_W, ROW_H);
                if (pitch % 12 == 0) {   /* C 标注 */
                    g2.setColor(black ? SUB : DIM);
                    g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
                    g2.drawString(noteName(pitch), 4, y + ROW_H - 3);
                }
            }
            /* 4.0 小5：网格细分弱线（按 snapDiv，比拍线更淡，跳过整拍） */
            if (snapDiv > 4) {
                g2.setStroke(new BasicStroke(1.0f));
                g2.setColor(new Color(GRID.getRed(), GRID.getGreen(), GRID.getBlue(), 56));
                double step = 4.0 / snapDiv;
                for (double b = step; b < totalBeats; b += step) {
                    if (Math.abs(b - Math.round(b)) < 1e-6) continue;
                    int x = gridLeft + (int) (b * cellW);
                    g2.drawLine(x, RULER_H, x, RULER_H + KEYS * ROW_H);
                }
            }
            /* 网格：拍细线 + 小节粗线分层（专业 DAW 网格惯例） */
            g2.setStroke(new BasicStroke(1.0f));
            for (int beat = 1; beat < totalBeats; beat++) {
                if (beat % 4 == 0) continue;
                int x = gridLeft + (int) (beat * cellW);
                g2.setColor(GRID);
                g2.drawLine(x, RULER_H, x, RULER_H + KEYS * ROW_H);
            }
            g2.setStroke(new BasicStroke(1.6f));
            for (int bar = 0; bar <= totalBeats / 4; bar++) {
                int x = gridLeft + bar * 4 * cellW;
                g2.setColor(GRID_ACC);
                g2.drawLine(x, RULER_H, x, RULER_H + KEYS * ROW_H);
            }
            g2.setStroke(new BasicStroke(1.0f));
            /* 和弦名显示：识别轨显示检测结果（低置信标 ? 变灰），其他轨沿用逐小节推断 */
            if (selTrack != null) {
                g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 10));
                if (!selTrack.chordBlocks.isEmpty()) {
                    for (ChordBlock cb : selTrack.chordBlocks) {
                        String label = cb.name + (cb.lowConf ? "?" : "");
                        int cx = gridLeft + (int) (cb.beat * cellW) + 3;
                        int tw = g2.getFontMetrics().stringWidth(label) + 6;
                        g2.setColor(new Color(BG0.getRed(), BG0.getGreen(), BG0.getBlue(), cb.lowConf ? 140 : 175));
                        g2.fillRoundRect(cx - 2, RULER_H + 2, tw, 12, 4, 4);
                        g2.setColor(cb.lowConf ? SUB : GOLD);
                        g2.drawString(label, cx, RULER_H + 12);
                    }
                } else {
                    int barCount = (int) (totalBeats / 4);
                    for (int bar = 0; bar < barCount; bar++) {
                        String ch = guessChord(selTrack, bar * 4, bar * 4 + 4);
                        if (ch.isEmpty()) continue;
                        int cx = gridLeft + bar * 4 * cellW + 4;
                        g2.setColor(new Color(BG0.getRed(), BG0.getGreen(), BG0.getBlue(), 175));
                        g2.fillRoundRect(cx - 2, RULER_H + 2, 34, 12, 4, 4);
                        g2.setColor(GOLD);
                        g2.drawString(ch, cx, RULER_H + 12);
                    }
                }
            }
            /* 音符（垂直渐变填充，DAW 质感；选中白色粗框 / 悬停亮色细框） */
            for (Track t : tracks) {
                if (hideOthers && t != selTrack) continue;   /* 4.0 小4：隐藏非选中轨不绘制 */
                boolean audible = !t.mute && (!hasSolo() || t.solo);
                Color base = audible ? t.color : t.color.darker();
                for (Note n : t.notes) {
                    int x = gridLeft + (int) (n.start * cellW);
                    int w = Math.max(6, (int) (n.dur * cellW) - 3);
                    int y = RULER_H + (BASE_MIDI + KEYS - 1 - n.pitch) * ROW_H;
                    Color hi = new Color(Math.min(255, base.getRed() + 40), Math.min(255, base.getGreen() + 40), Math.min(255, base.getBlue() + 40));
                    g2.setPaint(new GradientPaint((float) x, (float) y, hi, (float) x, (float) (y + ROW_H - 2), base));
                    g2.fillRoundRect(x + 1, y + 1, w, ROW_H - 3, 5, 5);
                    g2.setPaint(null);
                    g2.setColor(base.darker());
                    g2.drawRoundRect(x + 1, y + 1, w, ROW_H - 3, 5, 5);
                    /* 力度条：音符底部 3px，vel 越大越长越亮 */
                    double velF = Math.max(0.05, Math.min(1, n.vel));
                    int velW = Math.max(3, (int) (w * velF));
                    g2.setColor(new Color(BG0.getRed(), BG0.getGreen(), BG0.getBlue(), 150));
                    g2.fillRect(x + 1, y + ROW_H - 3, w, 3);
                    g2.setColor(velF > 0.8 ? GOLD : velF > 0.5 ? new Color(0x7F, 0xC4, 0xFF) : new Color(0x4A, 0x5A, 0x72));
                    g2.fillRect(x + 1, y + ROW_H - 3, velW, 3);
                    if (n == selected) {
                        g2.setColor(new Color(0xFF, 0xFF, 0xFF));
                        g2.setStroke(new BasicStroke(2.0f));
                        g2.drawRoundRect(x, y, w + 1, ROW_H - 1, 6, 6);
                        g2.setStroke(new BasicStroke(1.0f));
                    } else if (n == hover) {
                        g2.setColor(new Color(0xCF, 0xE0, 0xFF));
                        g2.drawRoundRect(x, y, w + 1, ROW_H - 1, 6, 6);
                        /* 4.0 悬浮信息气泡：音符悬停显示 音高名/MIDI/起始拍/时长/力度 */
                        g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
                        String[] lines = {
                                noteName(n.pitch) + " · MIDI " + n.pitch,
                                "起始 " + String.format("%.1f", n.start) + " 拍 · 时长 " + String.format("%.1f", n.dur) + " 拍",
                                "力度 " + Math.round(n.vel * 100) + "%"
                        };
                        int tw = 0;
                        for (String ln : lines) tw = Math.max(tw, g2.getFontMetrics().stringWidth(ln));
                        tw += 22;
                        int th = lines.length * 16 + 10;
                        int bx = x + w + 8, by = y - 6;
                        if (bx + tw > getWidth() - 4) bx = Math.max(4, x - tw - 8);
                        if (by + th > getHeight() - 4) by = Math.max(4, getHeight() - 4 - th);
                        if (by < 4) by = 4;
                        g2.setColor(new Color(12, 14, 18, 238));
                        g2.fillRoundRect(bx, by, tw, th, 8, 8);
                        g2.setColor(new Color(0xB6, 0xFF, 0x5C, 210));
                        g2.drawRoundRect(bx, by, tw, th, 8, 8);
                        g2.setColor(new Color(0xE6, 0xEC, 0xF2));
                        int ty = by + 15;
                        for (String ln : lines) { g2.drawString(ln, bx + 10, ty); ty += 16; }
                    }
                }
            }
            /* D5 音频轨波形：audioStart 起按音频时长画波形块（含裁剪灰区 + 淡入淡出遮罩 + 选中描边） */
            for (Track t : tracks) {
                if (hideOthers && t != selTrack) continue;   /* 4.0 小4：隐藏非选中轨不绘制 */
                if (t.audioFile == null || t.waveFull == null || t.waveFull.length == 0) continue;
                double durBeats = t.audioDurS * bpm / 60.0;
                if (durBeats <= 0) continue;
                int ax = gridLeft + (int) (t.audioStart * cellW);
                int aw = Math.max(2, (int) (durBeats * cellW));
                boolean audible = !t.mute && (!hasSolo() || t.solo);
                Color base = audible ? t.color : t.color.darker();
                int top = RULER_H + 3, bot = RULER_H + KEYS * ROW_H - 3;
                int midY = (top + bot) / 2;
                int half = Math.max(2, (bot - top) / 2 - 2);
                /* 裁剪有效区（比例） */
                double ts = Math.max(0, t.trimStart);
                double te = t.trimEnd < 0 ? t.audioDurS : Math.min(t.audioDurS, t.trimEnd);
                if (te < ts + 0.01) te = Math.min(t.audioDurS, ts + 0.01);
                double t0 = ts / Math.max(1e-6, t.audioDurS), t1 = te / Math.max(1e-6, t.audioDurS);
                int ix0 = ax + (int) (aw * t0), ix1 = ax + (int) (aw * t1);
                if (ix1 < ix0) { int tt = ix0; ix0 = ix1; ix1 = tt; }
                /* 底条 + 裁剪灰区 */
                g2.setColor(new Color(BG0.getRed(), BG0.getGreen(), BG0.getBlue(), 200));
                g2.fillRect(ax, top, aw, bot - top);
                g2.setColor(new Color(30, 34, 42, 210));
                g2.fillRect(ax, top, Math.max(0, ix0 - ax), bot - top);
                g2.fillRect(ix1, top, Math.max(0, ax + aw - ix1), bot - top);
                /* 有效区波形（随 Ctrl+滚轮水平缩放拉伸） */
                int n = t.waveFull.length;
                g2.setColor(base);
                for (int x = ix0; x <= ix1; x++) {
                    int idx = (x - ix0) * n / Math.max(1, ix1 - ix0);
                    if (idx < 0 || idx >= n) continue;
                    int v = Math.max(1, (int) (t.waveFull[idx] / 10000.0 * half));
                    g2.drawLine(x, midY - v, x, midY + v);
                }
                /* 淡入遮罩（左端渐变压暗） */
                if (t.fadeInS > 0.01) {
                    int fw = Math.max(1, (int) (t.fadeInS * bpm / 60.0 * cellW));
                    fw = Math.min(fw, Math.max(1, ix1 - ix0));
                    for (int x = 0; x < fw; x++) {
                        int a = 225 - 225 * x / Math.max(1, fw);
                        g2.setColor(new Color(15, 17, 22, a));
                        g2.drawLine(ix0 + x, top, ix0 + x, bot);
                    }
                }
                /* 淡出遮罩（右端渐变压暗） */
                if (t.fadeOutS > 0.01) {
                    int fw = Math.max(1, (int) (t.fadeOutS * bpm / 60.0 * cellW));
                    fw = Math.min(fw, Math.max(1, ix1 - ix0));
                    for (int x = 0; x < fw; x++) {
                        int a = 225 * x / Math.max(1, fw);
                        g2.setColor(new Color(15, 17, 22, a));
                        g2.drawLine(ix1 - 1 - x, top, ix1 - 1 - x, bot);
                    }
                }
                /* 描边 + 轨道名 */
                g2.setColor(t == selTrack ? new Color(0xFF, 0xFF, 0xFF) : new Color(120, 128, 142, 150));
                g2.setStroke(new BasicStroke(t == selTrack ? 1.6f : 1.0f));
                g2.drawRect(ix0, top, Math.max(1, ix1 - ix0), bot - top - 1);
                g2.setStroke(new BasicStroke(1.0f));
                g2.setColor(TEXT);
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                g2.drawString(t.name + "（音频）", ax + 4, top + 13);
                if (ts > 0.01 || te < t.audioDurS - 0.01) {
                    g2.setColor(GOLD);
                    g2.drawString("已裁剪", ix1 - 26, top + 13);
                }
            }
            /* 音量包络线（选中轨，有控制点时显示；黄色折线+圆点） */
            if (selTrack != null && !selTrack.volEnv.isEmpty()) {
                g2.setStroke(new BasicStroke(1.5f));
                int prevX = -1, prevY = -1;
                for (double[] p : selTrack.volEnv) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = envY(p[1]);
                    if (prevX >= 0) {
                        g2.setColor(new Color(GOLD.getRed(), GOLD.getGreen(), GOLD.getBlue(), 180));
                        g2.drawLine(prevX, prevY, x, y);
                    }
                    prevX = x; prevY = y;
                }
                for (double[] p : selTrack.volEnv) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = envY(p[1]);
                    boolean sel = envSel.contains(p);
                    g2.setColor(p == envDragPoint ? new Color(0xFF, 0xFF, 0xFF) : sel ? new Color(0xB6, 0xFF, 0x5C) : GOLD);
                    g2.fillOval(x - (sel ? 5 : 4), y - (sel ? 5 : 4), sel ? 10 : 8, sel ? 10 : 8);
                    if (sel) {   /* 选中点：亮绿外圈 */
                        g2.setColor(new Color(0xB6, 0xFF, 0x5C, 190));
                        g2.drawOval(x - 7, y - 7, 14, 14);
                    }
                }
                g2.setStroke(new BasicStroke(1.0f));
            }
            /* C1 声像自动化线（选中轨，有控制点时显示；青色折线+圆点，与黄色音量包络区分） */
            if (selTrack != null && !selTrack.panEnv.isEmpty()) {
                g2.setStroke(new BasicStroke(1.5f));
                int prevX = -1, prevY = -1;
                for (double[] p : selTrack.panEnv) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = panY(p[1]);
                    if (prevX >= 0) {
                        g2.setColor(new Color(0x4F, 0xE3, 0xE3, 180));
                        g2.drawLine(prevX, prevY, x, y);
                    }
                    prevX = x; prevY = y;
                }
                for (double[] p : selTrack.panEnv) {
                    int x = gridLeft + (int) (p[0] * cellW);
                    int y = panY(p[1]);
                    boolean sel = envSel.contains(p);
                    g2.setColor(p == envDragPoint ? new Color(0xFF, 0xFF, 0xFF) : sel ? new Color(0xB6, 0xFF, 0x5C) : new Color(0x4F, 0xE3, 0xE3));
                    g2.fillOval(x - (sel ? 5 : 4), y - (sel ? 5 : 4), sel ? 10 : 8, sel ? 10 : 8);
                    if (sel) {   /* 选中点：亮绿外圈 */
                        g2.setColor(new Color(0xB6, 0xFF, 0x5C, 190));
                        g2.drawOval(x - 7, y - 7, 14, 14);
                    }
                }
                g2.setStroke(new BasicStroke(1.0f));
            }
            /* 4.0 自动化批量：框选矩形（半透明绿填充 + 亮绿描边，速度曲线画在标尺带） */
            if (envBatchDragging && envSelA != null && envSelB != null) {
                int ax = gridLeft + (int) (Math.min(envSelA[0], envSelB[0]) * cellW);
                int bx = gridLeft + (int) (Math.max(envSelA[0], envSelB[0]) * cellW);
                int ay, by;
                if (tempoEdit) { ay = tempoY(Math.max(envSelA[1], envSelB[1])); by = tempoY(Math.min(envSelA[1], envSelB[1])); }
                else if (panEdit) { ay = panY(Math.max(envSelA[1], envSelB[1])); by = panY(Math.min(envSelA[1], envSelB[1])); }
                else { ay = envY(Math.max(envSelA[1], envSelB[1])); by = envY(Math.min(envSelA[1], envSelB[1])); }
                int w = Math.max(2, bx - ax);
                int h = Math.max(2, by - ay);
                g2.setColor(new Color(0xB6, 0xFF, 0x5C, 36));
                g2.fillRect(ax, ay, w, h);
                g2.setColor(new Color(0xB6, 0xFF, 0x5C, 220));
                g2.setStroke(new BasicStroke(1.2f));
                g2.drawRect(ax, ay, w, h);
                g2.setStroke(new BasicStroke(1.0f));
            }
            /* 播放位置线（4.0.3：外层淡红光晕 + 细亮芯线，DAW 播放头质感） */
            if (playing || playPos > 0) {
                int x = gridLeft + (int) (playPos * cellW);
                g2.setColor(new Color(PLAY.getRed(), PLAY.getGreen(), PLAY.getBlue(), 40));
                g2.setStroke(new BasicStroke(5f));
                g2.drawLine(x, RULER_H, x, RULER_H + KEYS * ROW_H);
                g2.setColor(PLAY);
                g2.setStroke(new BasicStroke(2f));
                g2.drawLine(x, RULER_H, x, RULER_H + KEYS * ROW_H);
                /* 播放头（时间线上的小三角） */
                g2.setColor(PLAY);
                int[] xs = { x - 5, x + 5, x };
                int[] ys = { RULER_H, RULER_H, RULER_H - 8 };
                g2.fillPolygon(xs, ys, 3);
                g2.setStroke(new BasicStroke(1.0f));
            }
            g2.dispose();
        }

        private boolean hasSolo() {
            for (Track t : tracks) if (t.solo) return true;
            return false;
        }
    }

    private static boolean isBlackKey(int pitch) {
        int r = pitch % 12;
        return r == 1 || r == 3 || r == 6 || r == 8 || r == 10;
    }

    /** 每小节音符 → 推断和弦名（大三/小三，命中音数最多者） */
    private String guessChord(Track t, int beatStart, int beatEnd) {
        boolean[] has = new boolean[12];
        int cnt = 0;
        for (Note n : t.notes) {
            if (n.start >= beatStart && n.start < beatEnd) { has[n.pitch % 12] = true; cnt++; }
        }
        if (cnt == 0) return "";
        String best = null; int bestScore = 0;
        String[] names = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        for (int r = 0; r < 12; r++) {
            for (int ti = 0; ti < 2; ti++) {
                int[] tri = ti == 0 ? new int[]{r, (r + 4) % 12, (r + 7) % 12} : new int[]{r, (r + 3) % 12, (r + 7) % 12};
                int score = 0;
                for (int pc : tri) if (has[pc]) score++;
                if (score > bestScore) { bestScore = score; best = names[r] + (ti == 0 ? "" : "m"); }
            }
        }
        return best;
    }

    /* ===== 鼓机步进音序器（FL 风格 16 步格点，写入选中鼓音轨） ===== */
    private void openDrumMachine() {
        if (selTrack == null || selTrack.instrument != 7) {
            JOptionPane.showMessageDialog(this, "请先在音轨行把音色切到「鼓」，再点卷帘选中那条鼓轨", "鼓机", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (drumDialog != null) { drumDialog.setVisible(true); rebuildDrumCells(); return; }
        drumDialog = new javax.swing.JDialog((java.awt.Frame) SwingUtilities.getWindowAncestor(this), "鼓机步进音序器（16 步 = 4 拍，点格写入/删除鼓轨音符）", false);
        JPanel body = new JPanel(new BorderLayout(6, 6));
        body.setBackground(BG);
        JPanel grid = new JPanel(new GridLayout(DRUM_PITCHES.length + 1, 17, 2, 2));
        grid.setBackground(BG);
        grid.add(new JLabel("鼓件", SwingConstants.CENTER));
        for (int s = 0; s < 16; s++) {
            JLabel l = new JLabel("" + (s + 1), SwingConstants.CENTER);
            l.setFont(new Font("Microsoft YaHei", Font.PLAIN, 9));
            l.setForeground(SUB);
            grid.add(l);
        }
        drumCells = new javax.swing.JToggleButton[DRUM_PITCHES.length][16];
        for (int r = 0; r < DRUM_PITCHES.length; r++) {
            JLabel rowL = new JLabel(DRUM_NAMES[r], SwingConstants.CENTER);
            rowL.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            rowL.setForeground(TEXT);
            grid.add(rowL);
            for (int s = 0; s < 16; s++) {
                final int step = s, pitch = DRUM_PITCHES[r];
                javax.swing.JToggleButton b = new javax.swing.JToggleButton();
                b.setPreferredSize(new Dimension(30, 26));
                b.setBackground(new Color(0x24, 0x2E, 0x3E));
                b.setToolTipText(DRUM_NAMES[r] + " · 第 " + (s + 1) + " 步");
                b.addActionListener(ev -> toggleDrumStep(step, pitch, b.isSelected()));
                drumCells[r][s] = b;
                grid.add(b);
            }
        }
        body.add(grid, BorderLayout.CENTER);
        JPanel foot = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        foot.setOpaque(false);
        JButton clearBtn = new JButton("清空鼓轨");
        darkButton(clearBtn);
        clearBtn.addActionListener(ev -> {
            if (selTrack == null || selTrack.instrument != 7) return;
            pushUndo();
            selTrack.notes.removeIf(n -> n.pitch == 36 || n.pitch == 38 || n.pitch == 42 || n.pitch == 46 || n.pitch == 39);
            roll.repaint();
            rebuildDrumCells();
        });
        foot.add(clearBtn);
        JLabel tip = new JLabel("点格亮 = 有鼓点；播放时高亮跟随当前步");
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        tip.setForeground(SUB);
        foot.add(tip);
        body.add(foot, BorderLayout.SOUTH);
        drumDialog.setContentPane(body);
        drumDialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosing(java.awt.event.WindowEvent e) { if (drumTimer != null) drumTimer.stop(); }
        });
        drumTimer = new Timer(160, ev -> highlightDrumStep());
        drumTimer.start();
        rebuildDrumCells();
        drumDialog.pack();
        drumDialog.setLocationRelativeTo(this);
        drumDialog.setVisible(true);
    }

    private void toggleDrumStep(int step, int pitch, boolean on) {
        if (selTrack == null || selTrack.instrument != 7) return;
        double b = step * 0.25;
        Note hit = null;
        for (Note n : selTrack.notes) if (Math.abs(n.start - b) < 0.01 && n.pitch == pitch) { hit = n; break; }
        if (on && hit == null) {
            pushUndo();
            selTrack.notes.add(new Note(b, 0.25, pitch));
            selTrack.notes.sort((a, c) -> Double.compare(a.start, c.start));
            roll.repaint();
        } else if (!on && hit != null) {
            pushUndo();
            selTrack.notes.remove(hit);
            roll.repaint();
        }
    }

    private void rebuildDrumCells() {
        if (drumCells == null || selTrack == null || selTrack.instrument != 7) return;
        for (int r = 0; r < drumCells.length; r++) {
            for (int s = 0; s < 16; s++) {
                boolean on = false;
                double b = s * 0.25;
                for (Note n : selTrack.notes) if (Math.abs(n.start - b) < 0.01 && n.pitch == DRUM_PITCHES[r]) { on = true; break; }
                drumCells[r][s].setSelected(on);
            }
        }
    }

    private void highlightDrumStep() {
        if (drumCells == null || !drumDialog.isVisible()) return;
        int step = ((int) Math.floor(playPos * 4) % 16 + 16) % 16;
        for (int r = 0; r < drumCells.length; r++) {
            for (int s = 0; s < 16; s++) {
                drumCells[r][s].setBackground(s == step ? new Color(0x4D, 0xD9, 0xFF) : new Color(0x24, 0x2E, 0x3E));
            }
        }
    }

    /** 段落复制：选中轨全部音符复制一份平移到 +16 拍（4 小节副歌） */
    private void duplicateSection() {
        if (selTrack == null || selTrack.notes.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先选中一条有音符的音轨", "复制段落", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        pushUndo();
        int shift = 16;
        for (Note n : new ArrayList<>(selTrack.notes)) {
            selTrack.notes.add(new Note(n.start + shift, n.dur, n.pitch));
        }
        double maxEnd = 0;
        for (Note n : selTrack.notes) maxEnd = Math.max(maxEnd, n.start + n.dur);
        if (maxEnd > totalBeats) {
            totalBeats = (int) Math.ceil(maxEnd / 4.0) * 4;
            roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
            roll.revalidate();
        }
        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
        roll.repaint();
        posLabel.setText("已把「" + selTrack.name + "」整体复制到 +16 拍（副歌段）");
    }

    /* ==================== 和弦模板一键生成（4.0 和弦进阶：扩展模板库 + 自定义库） ==================== */
    private static final String[][] CHORD_PROGS = {
            {"卡农进行", "C", "G", "Am", "Em", "F", "C", "F", "G"},
            {"4536251", "F", "G", "Em", "Am", "Dm", "G", "C"},
            {"1645 万能", "C", "Am", "F", "G"},
            {"抒情", "Am", "F", "C", "G"},
            {"251 爵士", "Dm7", "G7", "Cmaj7"},
            {"1564 流行", "C", "G", "Am", "Em", "F", "C", "F", "G"},
            {"1625 经典", "C", "Am", "Dm", "G"},
            {"小调 6-4-1-5", "Am", "F", "C", "G"},
            {"12 小节蓝调", "C7", "F7", "C7", "C7", "F7", "F7", "C7", "C7", "G7", "F7", "C7", "G7"}
    };
    private static final String CHORD_LIB_FILE = System.getProperty("user.dir") + "\\chord_lib.json";   /* 自定义和弦库（配置目录，独立于工程） */
    private java.util.List<String[]> allProgs = new java.util.ArrayList<>();   /* 内置 + 自定义模板（首元素=模板名） */

    private static int parseRoot(String r) {
        switch (r) {
            case "C": return 0; case "C#": return 1; case "D": return 2; case "D#": return 3;
            case "E": return 4; case "F": return 5; case "F#": return 6; case "G": return 7;
            case "G#": return 8; case "A": return 9; case "A#": return 10; case "B": return 11;
            default: return 0;
        }
    }

    /** 按选定模板给选中旋律轨铺「模板和弦 + 模板贝斯」两条轨（序列循环到旋律结束） */
    private void applyChordProg() {
        java.util.List<String[]> progs = allProgs;
        if (progBox.getSelectedIndex() < 0 || progBox.getSelectedIndex() >= progs.size()) return;
        applyProg(progs.get(progBox.getSelectedIndex()));
    }

    /** 4.0 和弦进阶：按任意模板（内置/自定义）铺和弦+贝斯，和弦名支持复杂品质（Am7/Dm7/G7…） */
    private void applyProg(String[] prog) {
        Track mel = selTrack;
        if (mel == null || mel.audioFile != null || mel.notes.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先选中一条有音符的旋律轨，再选模板铺和弦", "和弦模板", JOptionPane.WARNING_MESSAGE);
            return;
        }
        pushUndo();
        double end = 0;
        for (Note n : mel.notes) end = Math.max(end, n.start + n.dur);
        int beats = (int) Math.ceil(end / 4.0) * 4;
        if (beats < 8) beats = 8;
        if (beats > totalBeats) {
            totalBeats = beats;
            roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
            roll.revalidate();
        }
        int bars = beats / 4;
        int nChords = prog.length - 1;
        tracks.removeIf(x -> "模板和弦".equals(x.name) || "模板贝斯".equals(x.name));
        Track chord = new Track("模板和弦", 3, TRACK_COLORS[1]);
        Track bass = new Track("模板贝斯", 2, TRACK_COLORS[2]);
        for (int b = 0; b < bars; b++) {
            String name = prog[1 + (b % nChords)];
            String root = chordRootOf(name);
            int rootPc = rootPc(root);
            int base = 36 + rootPc;
            int[] tri = chordIntervals(q2k(chordQualityOf(name)));
            for (int i = 0; i < tri.length; i++) chord.notes.add(new Note(b * 4.0, 4.0, base + tri[i]));
            bass.notes.add(new Note(b * 4.0, 4.0, base));
        }
        tracks.add(chord);
        tracks.add(bass);
        selTrack = chord;
        refreshTrackList();
        roll.repaint();
        posLabel.setText("已按「" + prog[0] + "」铺好 " + bars + " 小节（模板和弦 + 模板贝斯）");
    }

    /** 4.0 和弦进阶：加载自定义和弦库（chord_lib.json：[{name, chords:[...]}]） */
    private void loadChordLib() {
        allProgs.clear();
        for (String[] p : CHORD_PROGS) allProgs.add(p);
        try {
            java.io.File f = new java.io.File(CHORD_LIB_FILE);
            if (f.exists()) {
                com.google.gson.JsonArray arr = com.google.gson.JsonParser.parseString(
                        new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonArray();
                for (com.google.gson.JsonElement e : arr) {
                    com.google.gson.JsonObject o = e.getAsJsonObject();
                    com.google.gson.JsonArray cs = o.getAsJsonArray("chords");
                    String[] p = new String[cs.size() + 1];
                    p[0] = o.get("name").getAsString();
                    for (int i = 0; i < cs.size(); i++) p[i + 1] = cs.get(i).getAsString();
                    allProgs.add(p);
                }
            }
        } catch (Exception ignored) {}
        refreshProgBox();
    }

    private void saveChordLib() {
        try {
            java.io.File f = new java.io.File(CHORD_LIB_FILE);
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (int i = CHORD_PROGS.length; i < allProgs.size(); i++) {   /* 只存自定义部分 */
                String[] p = allProgs.get(i);
                com.google.gson.JsonObject o = new com.google.gson.JsonObject();
                o.addProperty("name", p[0]);
                com.google.gson.JsonArray cs = new com.google.gson.JsonArray();
                for (int j = 1; j < p.length; j++) cs.add(p[j]);
                o.add("chords", cs);
                arr.add(o);
            }
            java.nio.file.Files.write(f.toPath(), arr.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private void refreshProgBox() {
        String[] names = new String[allProgs.size()];
        for (int i = 0; i < allProgs.size(); i++) names[i] = allProgs.get(i)[0];
        progBox.setModel(new javax.swing.DefaultComboBoxModel<>(names));
    }

    /** 4.0 和弦进阶对话框：扩展模板库（内置+自定义，可保存/删除）+ 全局和弦替换 */
    private void openChordProgDialog() {
        final java.util.List<String[]> progs = new java.util.ArrayList<>(allProgs);
        final javax.swing.DefaultListModel<String> m = new javax.swing.DefaultListModel<>();
        for (String[] p : progs) {
            StringBuilder sb = new StringBuilder(p[0] + "　");
            for (int i = 1; i < p.length; i++) { sb.append(p[i]); if (i < p.length - 1) sb.append(" → "); }
            m.addElement(sb.toString());
        }
        final javax.swing.JList<String> list = new javax.swing.JList<>(m);
        list.setBackground(BG0);
        list.setForeground(new Color(0xE6, 0xEC, 0xF2));
        list.setBorder(BorderFactory.createLineBorder(BG3));
        list.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        list.setSelectedIndex(0);

        JPanel body = new JPanel(new BorderLayout(8, 8));
        body.setBackground(BG2);
        body.setBorder(new EmptyBorder(12, 14, 10, 14));
        JTextArea tip = new JTextArea("模板库：内置走向 + 自定义（chord_lib.json）。选中模板 →「铺和弦」给旋律轨铺 模板和弦+模板贝斯。\n「保存当前为模板」= 把选中轨的和弦标签序列存入自定义库（可在工具行下拉直接选）。");
        tip.setEditable(false); tip.setOpaque(false);
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        tip.setForeground(new Color(0xE6, 0xEC, 0xF2));
        tip.setLineWrap(true);
        body.add(tip, BorderLayout.NORTH);

        JPanel bt = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        bt.setOpaque(false);
        JButton bApply = new JButton("铺和弦");
        darkButton(bApply);
        bApply.setToolTipText("把选中模板铺成「模板和弦 + 模板贝斯」到选中旋律轨");
        JButton bSave = new JButton("保存当前为模板");
        darkButton(bSave);
        bSave.setToolTipText("把选中轨的和弦标签序列存入自定义库（chord_lib.json）");
        JButton bDel = new JButton("删除自定义模板");
        darkButton(bDel);
        bDel.setToolTipText("删除选中的自定义模板（内置模板不可删）");
        bt.add(bApply); bt.add(bSave); bt.add(bDel);
        body.add(bt, BorderLayout.SOUTH);

        /* 全局替换区 */
        java.util.LinkedHashSet<String> used = new java.util.LinkedHashSet<>();
        for (Track tr : tracks) for (ChordBlock cb : tr.chordBlocks) used.add(cb.name);
        JPanel rep = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        rep.setOpaque(false);
        rep.setBorder(BorderFactory.createTitledBorder(BorderFactory.createLineBorder(BG3), "全局替换（工程内所有 = 源和弦的块换为目标，块内音符随根音差平移）",
                0, 0, new Font("Microsoft YaHei", Font.PLAIN, 10), new Color(0x8D, 0xA1, 0xB8)));
        JComboBox<String> srcBox = new JComboBox<>(used.toArray(new String[0]));
        srcBox.setToolTipText("源：工程内实际存在的和弦名");
        darkCombo(srcBox);
        JComboBox<String> dstRootBox = new JComboBox<>(new String[]{"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"});
        darkCombo(dstRootBox);
        JComboBox<String> dstQBox = new JComboBox<>(new String[]{"（大三）", "m", "7", "maj7", "m7", "dim", "aug", "sus2", "sus4"});
        darkCombo(dstQBox);
        JButton bRep = new JButton("应用全局替换");
        darkButton(bRep);
        bRep.setToolTipText("把工程所有「源和弦」块替换为目标根音+品质，块内识别轨音符整体平移（根音差半音）");
        rep.add(new JLabel("源：", SwingConstants.RIGHT)); rep.add(srcBox);
        rep.add(new JLabel("目标：", SwingConstants.RIGHT)); rep.add(dstRootBox); rep.add(dstQBox);
        rep.add(bRep);
        JPanel mid = new JPanel(new BorderLayout(8, 6));
        mid.setOpaque(false);
        mid.add(new JScrollPane(list), BorderLayout.CENTER);
        mid.add(rep, BorderLayout.SOUTH);
        body.add(mid, BorderLayout.CENTER);

        final JDialog dlg = new JDialog(SwingUtilities.getWindowAncestor(this), "和弦进阶", Dialog.ModalityType.MODELESS);
        dlg.setSize(720, 430);
        dlg.setLocationRelativeTo(SwingUtilities.getWindowAncestor(this));
        dlg.setBackground(BG2);

        bApply.addActionListener(e -> { if (list.getSelectedIndex() >= 0) applyProg(progs.get(list.getSelectedIndex())); });
        bSave.addActionListener(e -> {
            if (selTrack == null || selTrack.chordBlocks.isEmpty()) {
                JOptionPane.showMessageDialog(dlg, "请先选中一条带和弦标签的轨（如扒谱识别轨），再保存其进行", "和弦进阶", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            String name = JOptionPane.showInputDialog(dlg, "自定义模板名称：", "我的模板 " + (allProgs.size() - CHORD_PROGS.length + 1));
            if (name == null || name.trim().isEmpty()) return;
            java.util.List<ChordBlock> sorted = new java.util.ArrayList<>(selTrack.chordBlocks);
            sorted.sort((a, b) -> Double.compare(a.beat, b.beat));
            String[] p = new String[sorted.size() + 1];
            p[0] = name.trim();
            for (int i = 0; i < sorted.size(); i++) p[i + 1] = sorted.get(i).name;
            allProgs.add(p);
            saveChordLib();
            refreshProgBox();
            progs.add(p);
            StringBuilder sb = new StringBuilder(p[0] + "　");
            for (int i = 1; i < p.length; i++) { sb.append(p[i]); if (i < p.length - 1) sb.append(" → "); }
            m.addElement(sb.toString());
            list.setSelectedIndex(m.getSize() - 1);
            posLabel.setText("自定义模板已保存：「" + p[0] + "」(" + sorted.size() + " 个和弦)，存入 chord_lib.json");
        });
        bDel.addActionListener(e -> {
            int idx = list.getSelectedIndex();
            if (idx < CHORD_PROGS.length) { JOptionPane.showMessageDialog(dlg, "内置模板不可删除", "和弦进阶", JOptionPane.INFORMATION_MESSAGE); return; }
            if (idx < 0 || idx >= progs.size()) return;
            progs.remove(idx);
            allProgs.remove(idx);
            saveChordLib();
            refreshProgBox();
            m.remove(idx);
        });
        bRep.addActionListener(e -> globalReplaceChord(srcBox.getSelectedItem() == null ? "" : (String) srcBox.getSelectedItem(),
                (String) dstRootBox.getSelectedItem(), (String) dstQBox.getSelectedItem()));
        dlg.setContentPane(body);
        dlg.setVisible(true);
    }

    /** 4.0 和弦进阶：全局替换——工程内所有 = 源和弦的块换为目标根音+品质，块内识别轨音符按根音差整体平移 */
    private void globalReplaceChord(String src, String dstRoot, String dstQ) {
        if (src == null || src.isEmpty()) { JOptionPane.showMessageDialog(this, "工程里还没有和弦标签（先扒谱或导入和弦）", "全局替换", JOptionPane.WARNING_MESSAGE); return; }
        int delta = rootPc(dstRoot) - rootPc(chordRootOf(src));
        int cnt = 0;
        pushUndo();
        String dst = dstQ == null || dstQ.isEmpty() || "（大三）".equals(dstQ) ? dstRoot : dstRoot + dstQ;
        for (Track tr : tracks) {
            for (ChordBlock cb : tr.chordBlocks) {
                if (cb.name.equals(src)) {
                    cb.name = dst;
                    for (Note n : tr.notes) {
                        if (n.start >= cb.beat - 0.01 && n.start < cb.beat + cb.durBeats) {
                            n.pitch = Math.max(0, Math.min(127, n.pitch + delta));
                        }
                    }
                    cnt++;
                }
            }
        }
        roll.repaint();
        if (cnt == 0) posLabel.setText("没有找到「" + src + "」和弦块，未替换");
        else posLabel.setText("全局替换完成：把 " + cnt + " 个「" + src + "」换为「" + dst + "」（块内音符按根音差 " + (delta >= 0 ? "+" : "") + delta + " 半音平移，可 Ctrl+Z 撤销）");
    }

    /** 在指定拍铺和弦到选中轨（根音 C3 起步，低八度下沉更耐听） */
    private void placeChord(int beat) {
        if (selTrack == null) return;
        int root = chordRootBox.getSelectedIndex();
        int type = chordTypeBox.getSelectedIndex();
        int[] iv = type == 0 ? new int[]{0, 4, 7} : type == 1 ? new int[]{0, 3, 7} : new int[]{0, 4, 7, 10};
        for (int d : iv) {
            selTrack.notes.add(new Note(beat, 1.0, 36 + root + d));   /* C2 起步，留出旋律空间 */
        }
        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
        roll.repaint();
    }
    private static String noteName(int pitch) {
        String[] names = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        return names[pitch % 12] + (pitch / 12 - 1);
    }

    /* ==================== C3 和弦助手（v3.11 攒批期内）：和弦块编辑 + 整体转调 ==================== */

    /** 和弦名 → 根音（支持 C / C# / Bb 等写法） */
    private static String chordRootOf(String name) {
        if (name == null || name.isEmpty()) return "C";
        String r = name.substring(0, 1);
        if (name.length() > 1 && (name.charAt(1) == '#' || name.charAt(1) == 'b')) r += name.charAt(1);
        return r;
    }

    /** 和弦名 → 品质后缀（如 "Am7" → "m7"，"C" → ""） */
    private static String chordQualityOf(String name) {
        if (name == null || name.isEmpty()) return "";
        int i = 1;
        if (name.length() > 1 && (name.charAt(1) == '#' || name.charAt(1) == 'b')) i = 2;
        return name.substring(i);
    }

    /** 品质后缀 → chordIntervals 内部键名 */
    private static String q2k(String q) {
        switch (q) {
            case "m": return "min";
            case "7": return "dom7";
            case "maj7": return "maj7";
            case "m7": return "min7";
            case "dim": return "dim";
            case "aug": return "aug";
            case "sus2": return "sus2";
            case "sus4": return "sus4";
            default: return "maj";
        }
    }

    private static int qualityIndexOf(String q) {
        String[] list = {"", "m", "7", "maj7", "m7", "dim", "aug", "sus2", "sus4"};
        for (int i = 0; i < list.length; i++) if (list[i].equals(q)) return i;
        return 0;
    }

    /** 右键点和弦块 → 弹窗改根音/品质，同步重写该块识别轨音符 */
    private void editChordBlock(double beat) {
        ChordBlock blk = null;
        for (ChordBlock cb : selTrack.chordBlocks) {
            if (beat >= cb.beat && beat < cb.beat + cb.durBeats) { blk = cb; break; }
        }
        if (blk == null) return;
        String[] roots = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        JComboBox<String> rb = new JComboBox<>(roots);
        rb.setSelectedIndex(rootPc(chordRootOf(blk.name)));
        String[] quals = {"大三", "小三", "属七", "大七", "小七", "减三", "增三", "挂二", "挂四"};
        JComboBox<String> qb = new JComboBox<>(quals);
        qb.setSelectedIndex(qualityIndexOf(chordQualityOf(blk.name)));
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        p.setBackground(BG0);
        JLabel rl = new JLabel("根音"); rl.setForeground(TEXT);
        JLabel ql = new JLabel("品质"); ql.setForeground(TEXT);
        p.add(rl); p.add(rb); p.add(ql); p.add(qb);
        int r = JOptionPane.showConfirmDialog(this, p, "编辑和弦：" + blk.name, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION) return;
        pushUndo();
        String root = (String) rb.getSelectedItem();
        String q = new String[]{"", "m", "7", "maj7", "m7", "dim", "aug", "sus2", "sus4"}[qb.getSelectedIndex()];
        blk.name = root + q;
        /* 重写该块区间内的识别轨音符 */
        final ChordBlock fblk = blk;
        selTrack.notes.removeIf(n -> n.start >= fblk.beat && n.start < fblk.beat + fblk.durBeats);
        int[] iv = chordIntervals(q2k(q));
        int base = 48 + rootPc(root);
        for (int i : iv) {
            Note n = new Note(blk.beat, blk.durBeats, base + i);
            n.vel = blk.lowConf ? 0.55 : 0.8;
            selTrack.notes.add(n);
        }
        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
        roll.repaint();
        posLabel.setText("和弦已改为 " + blk.name);
    }

    /** C5 效果总线面板：每轨一行"送混响 / 送延迟"发送量滑块，实时改字段，播放/导出生效 */
    private void openBusDialog() {
        JPanel p = new JPanel(new java.awt.GridLayout(Math.max(1, tracks.size()), 1, 4, 4));
        p.setBackground(BG0);
        JLabel tip = new JLabel("发送量越大，该轨效果越重（0=不发送）；总线为全轨共享，空间感更统一");
        tip.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
        tip.setForeground(SUB);
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(tip, BorderLayout.NORTH);
        top.add(p, BorderLayout.CENTER);
        for (Track t : tracks) {
            JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            row.setOpaque(false);
            JLabel nl = new JLabel(t.name);
            nl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            nl.setForeground(t.color);
            nl.setPreferredSize(new Dimension(110, 22));
            row.add(nl);
            JLabel rl = new JLabel("送混响");
            rl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            rl.setForeground(SUB);
            row.add(rl);
            final JSlider rs = new JSlider(0, 100, (int) Math.round(t.sendReverb * 100));
            rs.setPreferredSize(new Dimension(120, 18));
            rs.addChangeListener(e -> t.sendReverb = rs.getValue() / 100.0);
            row.add(rs);
            JLabel dl = new JLabel("送延迟");
            dl.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
            dl.setForeground(SUB);
            row.add(dl);
            final JSlider ds = new JSlider(0, 100, (int) Math.round(t.sendDelay * 100));
            ds.setPreferredSize(new Dimension(120, 18));
            ds.addChangeListener(e -> t.sendDelay = ds.getValue() / 100.0);
            row.add(ds);
            p.add(row);
        }
        JOptionPane.showMessageDialog(this, top, "效果总线（C5）", JOptionPane.PLAIN_MESSAGE);
        roll.repaint();
    }

    /** 整体转调：所有轨音符 ± 半音，和弦标签同步转调（撤销可回退） */
    /** D4（v3.13 攒批期内）：AI 助手调用的公开转调（-12~+12 半音，撤销可回退） */
    public void transposeBy(int n) {
        n = Math.max(-12, Math.min(12, n));
        if (n == 0) return;
        pushUndo();
        String[] roots = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        int moved = 0;
        for (Track t : tracks) {
            for (Note nt : t.notes) {
                nt.pitch = Math.max(0, Math.min(127, nt.pitch + n));
                moved++;
            }
            for (ChordBlock cb : t.chordBlocks) {
                int pc = (rootPc(chordRootOf(cb.name)) + n + 120) % 12;
                cb.name = roots[pc] + chordQualityOf(cb.name);
            }
        }
        roll.repaint();
        posLabel.setText("已整体转调 " + (n > 0 ? "+" : "") + n + " 半音（" + moved + " 个音符，撤销可回退）");
    }

    private void transposeAll() {
        String in = JOptionPane.showInputDialog(this, "整体转调（半音，-12 ~ +12，负号=降调）：", "0");
        if (in == null) return;
        int n;
        try { n = Integer.parseInt(in.trim()); } catch (Exception e) { return; }
        transposeBy(n);
    }

    /* ==================== 轻量合成引擎 ==================== */
    /* 波形：0 正弦 1 方波 2 三角 3 锯齿 4 噪声 */
    private static class Voice {
        final int wave;
        final double a, d, s, r;   /* ADSR（秒） */
        final double harm;         /* 泛音强度 */
        Voice(int w, double a, double d, double s, double r, double h) {
            wave = w; this.a = a; this.d = d; this.s = s; this.r = r; harm = h;
        }
    }
    private static final Voice[] VOICES = {
            new Voice(0, 0.004, 0.35, 0.0, 0.30, 0.45),   /* 钢琴 */
            new Voice(0, 0.005, 0.55, 0.0, 0.40, 0.20),   /* 电钢 */
            new Voice(3, 0.010, 0.20, 0.65, 0.12, 0.10),  /* 贝斯 */
            new Voice(2, 0.250, 0.30, 0.70, 0.30, 0.15),  /* 弦乐 */
            new Voice(3, 0.002, 0.18, 0.0, 0.20, 0.60),   /* 吉他 */
            new Voice(1, 0.010, 0.06, 0.90, 0.10, 0.10),  /* 风琴 */
            new Voice(0, 0.002, 1.00, 0.0, 0.80, 1.80),   /* 铃 */
            new Voice(4, 0.001, 0.20, 0.0, 0.10, 0.0),    /* 鼓 */
            new Voice(3, 0.002, 0.15, 0.0, 0.22, 0.90),   /* 电吉他：锯齿+强泛音，失真感 */
            new Voice(2, 0.030, 0.15, 0.80, 0.10, 0.25),  /* 萨克斯：方波持续，温暖 */
            new Voice(0, 0.010, 0.40, 0.80, 0.25, 0.35),  /* 合唱：平滑持续 */
            new Voice(0, 0.002, 0.25, 0.0, 0.35, 0.70),   /* 木琴：短促清脆 */
            new Voice(5, 0.002, 1.20, 0.0, 0.30, 0.0),    /* 古筝：拨弦泛音+长衰减（专用渲染） */
            new Voice(6, 0.030, 0.25, 0.85, 0.20, 0.0),   /* 二胡：拉弦持续+揉弦颤音（专用渲染） */
            new Voice(7, 0.020, 0.20, 0.80, 0.15, 0.0),   /* 笛子：吹奏+气声+颤音（专用渲染） */
            new Voice(8, 0.001, 0.40, 0.0, 0.25, 0.0),    /* 琵琶：短促明亮拨弦（专用渲染） */
            new Voice(9, 0.010, 0.60, 0.0, 0.40, 0.0),    /* 古琴：低沉慢起拨弦（专用渲染） */
            new Voice(0, 0.010, 0.30, 0.0, 0.10, 0.05)};  /* 采样：走 renderSample 真实 WAV 播放（占位） */

    /** 渲染单个音符到左右声道缓冲（ampL/ampR 支持声像；reverb 0..1 加回声混响；drum 按 MIDI 音高区分鼓件） */
    private void renderNote(float[][] buf, int start, int len, double freq, double ampL, double ampR, double reverb, Voice v, boolean drum, int midiPitch) {
        if (len <= 0 || (ampL <= 0.001 && ampR <= 0.001)) return;
        int sr = SR;
        double phase = 0, phase2 = 0;
        double twoPi = Math.PI * 2;
        int del1 = (int) (0.055 * sr);       /* 55ms 回声 */
        int del2 = (int) (0.110 * sr);       /* 110ms 回声 */
        double mix = Math.min(0.5, reverb * 0.35);
        for (int i = 0; i < len && start + i < buf[0].length; i++) {
            double t = i / (double) sr;
            double env;
            double tot = v.a + v.d + v.r;
            if (t < v.a) env = t / Math.max(v.a, 1e-5);
            else if (t < v.a + v.d) env = 1.0 - (t - v.a) / Math.max(v.d, 1e-5) * (1.0 - v.s);
            else if (t < tot) env = v.s * (1.0 - (t - v.a - v.d) / Math.max(v.r, 1e-5));
            else env = 0;
            if (env <= 0.001 && v.wave < 5) { phase = 0; continue; }
            double val;
            if (drum) {
                /* 鼓组音色：按 MIDI 音高区分鼓件（36 底鼓 / 38 军鼓 / 42 闭镲 / 46 开镲 / 39 击掌 / 41-49 嗵鼓） */
                double body;
                switch (midiPitch) {
                    case 36: /* 底鼓：低频突刺 */
                        body = Math.sin(twoPi * 65 * t) * Math.exp(-t * 9.0) * 1.1
                                + Math.sin(twoPi * 120 * t) * Math.exp(-t * 18.0) * 0.4;
                        break;
                    case 38: /* 军鼓：噪声 + 中频音 */
                        body = (Math.random() * 2 - 1) * Math.exp(-t * 11.0) * 0.85
                                + Math.sin(twoPi * 190 * t) * Math.exp(-t * 14.0) * 0.5;
                        break;
                    case 42: /* 闭镲：短促高频噪声 */
                        body = (Math.random() * 2 - 1) * Math.exp(-t * 35.0) * 0.7
                                + Math.sin(twoPi * 6000 * t) * Math.exp(-t * 30.0) * 0.25;
                        break;
                    case 46: /* 开镲：长高频噪声 */
                        body = (Math.random() * 2 - 1) * Math.exp(-t * 8.0) * 0.8
                                + Math.sin(twoPi * 6000 * t) * Math.exp(-t * 6.0) * 0.3;
                        break;
                    case 39: /* 击掌 */
                        body = (Math.random() * 2 - 1) * Math.exp(-t * 14.0) * 0.9
                                + Math.sin(twoPi * 1200 * t) * Math.exp(-t * 16.0) * 0.3;
                        break;
                    case 41: case 43: case 45: case 47: case 49: /* 嗵鼓：中频音调衰减 */
                        double tf = 350.0 * Math.pow(2, (midiPitch - 41) / 12.0);
                        body = Math.sin(twoPi * tf * t) * Math.exp(-t * 6.0) * 0.9
                                + (Math.random() * 2 - 1) * Math.exp(-t * 20.0) * 0.3;
                        break;
                    default: /* 通用鼓 */
                        body = (Math.random() * 2 - 1) * Math.exp(-t * 9.0) * 0.9
                                + Math.sin(twoPi * 100 * t) * Math.exp(-t * 12.0) * 0.4;
                        break;
                }
                val = body;
                val *= env;
            } else if (v.wave >= 5) {
                /* ===== 中国风乐器专用渲染（自定义包络+泛音，wave 5=古筝 6=二胡 7=笛子 8=琵琶 9=古琴） ===== */
                double env2, w;
                switch (v.wave) {
                    case 5: /* 古筝：拨弦，快速起音+高次泛音随高频快速衰减（指甲刮弦感） */
                        env2 = Math.min(1, t / 0.004) * Math.exp(-t * 2.4);
                        w = Math.sin(twoPi * freq * t)
                                + 0.5 * Math.sin(twoPi * 2 * freq * t) * Math.exp(-t * 1.5)
                                + 0.25 * Math.sin(twoPi * 3 * freq * t) * Math.exp(-t * 3.0)
                                + 0.12 * Math.sin(twoPi * 4 * freq * t) * Math.exp(-t * 4.5);
                        break;
                    case 6: /* 二胡：拉弦持续 + 5.2Hz 揉弦颤音 */
                        env2 = Math.min(1, t / 0.03) * (0.85 + 0.15 * Math.exp(-t * 2.0));
                        w = 2.0 * (freq * t - Math.floor(0.5 + freq * t)) * (1 + 0.16 * Math.sin(twoPi * 5.2 * t))
                                + 0.35 * Math.sin(twoPi * freq * t);
                        break;
                    case 7: /* 笛子：吹奏 + 气声 + 5.8Hz 颤音 */
                        env2 = Math.min(1, t / 0.02) * (0.8 + 0.2 * Math.exp(-t * 1.5));
                        w = Math.signum(Math.sin(twoPi * freq * t)) * 0.55 * (1 + 0.20 * Math.sin(twoPi * 5.8 * t))
                                + Math.sin(twoPi * freq * t) * 0.45
                                + (Math.random() * 2 - 1) * 0.08 * Math.exp(-t * 0.5);
                        break;
                    case 8: /* 琵琶：短促明亮拨弦 */
                        env2 = Math.min(1, t / 0.0015) * Math.exp(-t * 3.2);
                        w = Math.sin(twoPi * freq * t)
                                + 0.6 * Math.sin(twoPi * 2 * freq * t) * Math.exp(-t * 1.2)
                                + 0.3 * Math.sin(twoPi * 3 * freq * t) * Math.exp(-t * 2.2);
                        break;
                    default: /* 古琴：低沉慢起拨弦 + 按弦微噪声 */
                        env2 = Math.min(1, t / 0.012) * Math.exp(-t * 1.4);
                        w = Math.sin(twoPi * freq * t) * 0.85
                                + 0.2 * Math.sin(twoPi * 2 * freq * t) * Math.exp(-t * 0.8)
                                + (Math.random() * 2 - 1) * 0.04;
                        break;
                }
                val = w * 0.5 * env2;
            } else {
                double w;
                switch (v.wave) {
                    case 1: w = Math.signum(Math.sin(twoPi * freq * t)); break;
                    case 2: w = 2.0 / Math.PI * Math.asin(Math.sin(twoPi * freq * t)); break;
                    case 3: w = 2.0 * (freq * t - Math.floor(0.5 + freq * t)); break;
                    default: w = Math.sin(twoPi * freq * t);
                }
                val = w + v.harm * Math.sin(twoPi * freq * 2 * t) * 0.45;
                val *= 0.5;
                val *= env;
            }
            buf[0][start + i] += val * ampL;
            buf[1][start + i] += val * ampR;
            if (mix > 0.001) {
                if (start + i + del1 < buf[0].length) {
                    buf[0][start + i + del1] += val * ampL * mix;
                    buf[1][start + i + del1] += val * ampR * mix;
                }
                if (start + i + del2 < buf[0].length) {
                    buf[0][start + i + del2] += val * ampL * mix * 0.6;
                    buf[1][start + i + del2] += val * ampR * mix * 0.6;
                }
            }
            phase = 0;
        }
    }

    private boolean hasSolo() {
        for (Track t : tracks) if (t.solo) return true;
        return false;
    }

    /** 渲染整曲到 float[2][]（含节拍器） */
    private float[][] renderAll() {
        double spb = 60.0 / bpm;
        int total = (int) beatToSample(totalBeats) + SR + 1;
        float[][] buf = new float[2][total];
        boolean solo = hasSolo();
        /* C5 效果总线：各轨按发送量累加进共享混响/延迟总线，总线处理后返回叠加（Send/Return） */
        float[][] rb = new float[2][total];
        float[][] db = new float[2][total];
        double[] tl = new double[tracks.size()];
        /* 引擎 4.0 大1：多线程并发渲染——各轨合成互不依赖（Voice 只读/每轨独立缓冲），
         * 按可用核数并行渲染所有可见轨，全部完成后主线程统一叠加混音 + 效果总线。 */
        java.util.List<Track> vis = new java.util.ArrayList<>();
        for (Track t : tracks) if (!(t.mute || (solo && !t.solo))) vis.add(t);
        if (vis.isEmpty()) { trackLevels = tl; normalize(buf); return buf; }
        final int nCores = Math.max(2, Math.min(vis.size(), Runtime.getRuntime().availableProcessors()));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(nCores);
        java.util.List<java.util.concurrent.Future<float[][]>> futs = new java.util.ArrayList<>();
        for (Track t : vis) {
            final Track ft = t;
            futs.add(pool.submit(() -> renderTrack(ft)));
        }
        pool.shutdown();
        try {
            int ti = 0;
            int fi = 0;
            for (Track t : tracks) {
                if (t.mute || (solo && !t.solo)) continue;
                float[][] tb = futs.get(fi++).get();
                double pk = 0;
                for (int c = 0; c < 2; c++) for (int i = 0; i < tb[c].length; i++) { double a = Math.abs(tb[c][i]); if (a > pk) pk = a; }
                tl[ti++] = pk;
                for (int c = 0; c < 2; c++) {
                    for (int i = 0; i < tb[c].length && i < buf[c].length; i++) {
                        buf[c][i] += tb[c][i];
                        if (t.sendReverb > 0.001) rb[c][i] += tb[c][i] * t.sendReverb;
                        if (t.sendDelay > 0.001) db[c][i] += tb[c][i] * t.sendDelay;
                    }
                }
            }
        } catch (Exception ex) { /* 并行渲染异常：退化为串行兜底，保证不崩 */ }
        trackLevels = tl;
        busReverb(rb);
        busDelay(db);
        for (int c = 0; c < 2; c++) {
            for (int i = 0; i < buf[c].length; i++) buf[c][i] += rb[c][i] + db[c][i];
        }
        if (metronome) renderMetronome(buf, spb);
        normalize(buf);
        return buf;
    }

    /** C5 混响总线：4 组梳状延迟 + 反馈 + 低通阻尼（纯效果通道，100% wet） */
    private void busReverb(float[][] bus) {
        int n = bus[0].length;
        if (n <= 0) return;
        int[] dl = {(int) (0.051 * SR), (int) (0.068 * SR), (int) (0.110 * SR), (int) (0.131 * SR)};
        double g = 0.42;
        for (int c = 0; c < 2; c++) {
            float[] x = bus[c];
            float[] y = new float[n];
            for (int d : dl) {
                float[] bf = new float[d];
                int w = 0;
                for (int i = 0; i < n; i++) {
                    float del = bf[w];
                    bf[w] = (float) (x[i] + del * g);
                    y[i] += del * 0.25f;
                    w++;
                    if (w >= d) w = 0;
                }
            }
            double prev = 0;   /* 低通阻尼，避免梳状混响发亮发尖 */
            for (int i = 0; i < n; i++) {
                y[i] = (float) (y[i] * 0.72 + prev * 0.28);
                prev = y[i];
            }
            for (int i = 0; i < n; i++) x[i] = y[i];
        }
    }

    /** C5 延迟总线：反馈回声（纯效果通道，100% wet，625ms 基数） */
    private void busDelay(float[][] bus) {
        int n = bus[0].length;
        int d = (int) (0.625 * SR);
        if (n <= d) return;
        double fb = 0.38;
        for (int c = 0; c < 2; c++) {
            float[] x = bus[c];
            float[] y = new float[n];
            for (int i = 0; i < n; i++) y[i] = x[i];
            float[] bf = new float[d];
            int w = 0;
            for (int i = 0; i < n; i++) {
                float del = bf[w];
                bf[w] = (float) (y[i] + del * fb);
                if (i >= d) y[i] += del;
                w++;
                if (w >= d) w = 0;
            }
            for (int i = 0; i < n; i++) x[i] = y[i];
        }
    }

    /** 音频轨混入渲染缓冲：读 WAV → 按 audioStart 对齐叠加（遵循轨音量 + D5 裁剪/淡入淡出） */
    private void mixAudioTrack(float[][] buf, Track t) {
        try {
            java.io.File f = new java.io.File(t.audioFile);
            if (!f.exists()) return;
            javax.sound.sampled.AudioInputStream src = AudioSystem.getAudioInputStream(f);
            javax.sound.sampled.AudioFormat outFmt = new javax.sound.sampled.AudioFormat(SR, 16, 2, true, false);
            javax.sound.sampled.AudioInputStream conv = AudioSystem.getAudioInputStream(outFmt, src);
            java.io.ByteArrayOutputStream bout = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = conv.read(tmp, 0, tmp.length)) > 0) bout.write(tmp, 0, n);
            conv.close();
            byte[] data = bout.toByteArray();
            int totalS = data.length / 4;
            /* D5 裁剪区间（秒 → 采样）：只混入 [trimStart, trimEnd) 有效段 */
            double durS = totalS / (double) SR;
            double ts = Math.max(0, t.trimStart);
            double te = t.trimEnd < 0 ? durS : Math.min(durS, t.trimEnd);
            if (te < ts + 0.01) te = Math.min(durS, ts + 0.01);
            if (te > durS) te = durS;
            int segStart = (int) Math.min(totalS - 1, Math.max(0, ts * SR));
            int segLen = (int) Math.max(0, (te - ts) * SR);
            if (segLen <= 0) return;
            int startS = (int) beatToSample(t.audioStart);
            double amp = t.volume * 0.9;
            int fadeInS = (int) (Math.max(0, t.fadeInS) * SR);
            int fadeOutS = (int) (Math.max(0, t.fadeOutS) * SR);
            for (int i = 0; i < segLen; i++) {
                int di = segStart + i;          /* 数据索引（原文件） */
                int idx = startS + i;           /* 缓冲索引 */
                if (idx >= buf[0].length) break;
                short l = (short) ((data[di * 4] & 0xFF) | ((data[di * 4 + 1] & 0xFF) << 8));
                short r = (short) ((data[di * 4 + 2] & 0xFF) | ((data[di * 4 + 3] & 0xFF) << 8));
                double g = amp;
                g *= regionGainAt(t, di / (double) SR);   /* 4.0 波形专业版：区域编辑（静音/增益/交叉淡化） */
                if (i < fadeInS && fadeInS > 0) g *= i / (double) fadeInS;
                if (i >= segLen - fadeOutS && fadeOutS > 0) g *= (segLen - i) / (double) fadeOutS;
                buf[0][idx] += (l / 32768f) * g;
                buf[1][idx] += (r / 32768f) * g;
            }
        } catch (Exception ignored) {}
    }

    /** 加音频轨：选音频 → 按音频时长自动扩展小节容量，起点从第 0 拍（wav/mp3/flac 均支持，mp3/flac 自动转 wav） */
    private void addAudioTrack() {
        JFileChooser fc = new JFileChooser(new java.io.File(System.getProperty("user.dir") + "\\recordings"));
        fc.setDialogTitle("选择音频轨（WAV / MP3 / FLAC，非 WAV 自动转码）");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("音频文件 (*.wav;*.mp3;*.flac)", "wav", "mp3", "flac"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.io.File src = fc.getSelectedFile();
        java.io.File wav = src;
        try {
            String ext = src.getName().toLowerCase();
            if (ext.endsWith(".mp3") || ext.endsWith(".flac")) {
                wav = convertToWav(src);
                if (wav == null) { JOptionPane.showMessageDialog(this, "音频转码失败（需要 ffmpeg）", "编曲台", JOptionPane.ERROR_MESSAGE); return; }
            }
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(wav);
            double secs = ais.getFrameLength() / (double) ais.getFormat().getFrameRate();
            ais.close();
            pushUndo();
            Track t = new Track(src.getName(), 0, TRACK_COLORS[tracks.size() % TRACK_COLORS.length]);
            t.audioFile = wav.getAbsolutePath();
            t.srcPath = src.getAbsolutePath();   /* 记录原曲路径：拉伸对齐 BPM 时查 music_meta 缓存 */
            t.audioStart = 0;
            tracks.add(t);
            selTrack = t;
            int needBeats = Math.max((int) totalBeats, (int) Math.ceil(secs * bpm / 60.0 / 8.0) * 8);
            if (needBeats > 2048) needBeats = 2048;
            if (needBeats > totalBeats) {
                totalBeats = needBeats;
                roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
                roll.revalidate();
            }
            refreshTrackList();
            ensureWave(t);   /* D5 预载波形缓存与时长 */
            roll.repaint();
            posLabel.setText("音频轨已加入：" + src.getName() + "（时长 " + String.format("%.1f", secs) + " 秒）");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "读取音频失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** 用 ffmpeg 把 MP3/FLAC 转成 WAV（持久化到 composer_projects/imported，工程可保存） */
    private java.io.File convertToWav(java.io.File src) {
        try {
            String ff = null;
            for (String c : new String[]{ AppPaths.findFfmpeg(),
                    System.getProperty("user.dir") + "\\bin\\ffmpeg.exe",
                    System.getProperty("user.dir") + "\\app\\bin\\ffmpeg.exe" }) {
                if (new java.io.File(c).exists()) { ff = c; break; }
            }
            if (ff == null) return null;
            java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\composer_projects\\imported");
            dir.mkdirs();
            java.io.File out = new java.io.File(dir,
                    src.getName().replaceAll("(?i)\\.(mp3|flac)$", "") + ".wav");
            ProcessBuilder pb = new ProcessBuilder(ff, "-y", "-i", src.getAbsolutePath(), "-ar", "44100", "-ac", "2", out.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] tmp = new byte[8192];
            java.io.InputStream is = p.getInputStream();
            while (is.read(tmp) > 0) {}
            p.waitFor();
            return p.exitValue() == 0 && out.exists() ? out : null;
        } catch (Exception e) { return null; }
    }

    /* ==================== 音频自动对齐工程BPM（时间拉伸·变速不变调） ==================== */

    /** 音轨行右键菜单：音频轨提供「对齐工程 BPM」入口 */
    private void showTrackMenu(final Track t, MouseEvent e) {
        JPopupMenu m = new JPopupMenu();
        JMenuItem mi = new JMenuItem("音频自动对齐工程BPM（变速不变调）");
        mi.setToolTipText("相位声码器变速不变调：按 工程BPM/原曲BPM 自动拉伸，贴齐小节网格。结果缓存 audio_stretch，可 Ctrl+Z 撤销（仅音频轨可用）");
        mi.setEnabled(t.audioFile != null);   /* 3.0 收尾：未选中音频块时置灰，保留入口提示 */
        mi.addActionListener(ev -> stretchAudioToBpm(t));
        m.add(mi);
        m.addSeparator();
        JMenuItem miWave = new JMenuItem("波形编辑（裁剪 / 淡入淡出）");
        miWave.setToolTipText("D5 精简波形编辑器：波形缩放、片段裁剪、淡入淡出，直接编辑音频素材（仅音频轨可用，双击卷帘波形块也可打开）");
        miWave.setEnabled(t.audioFile != null);
        miWave.addActionListener(ev -> openWaveEditor(t));
        m.add(miWave);
        m.addSeparator();
        /* 4.0 采样器2.0：采样轨切片功能 */
        if (t.instrument == 17 && t.sampleFile != null) {
            if (t.slices == null) {
                JMenuItem miOns = new JMenuItem("鼓点切片（自动瞬态检测）");
                miOns.setToolTipText("4.0 采样器2.0：自动检测鼓点/瞬态，每个鼓点切成一片并分配琴键（36 起），原速触发打节奏");
                miOns.addActionListener(ev -> sliceTrackByOnsets(t));
                m.add(miOns);
                JMenu gridMenu = new JMenu("节拍网格切分");
                gridMenu.setToolTipText("按工程 BPM 把采样等分成节拍切片，每片占一个琴键");
                JMenuItem g16 = new JMenuItem("1/16 拍（细切）");
                g16.addActionListener(ev -> sliceTrackByGrid(t, 0.25));
                JMenuItem g8 = new JMenuItem("1/8 拍");
                g8.addActionListener(ev -> sliceTrackByGrid(t, 0.5));
                JMenuItem g4 = new JMenuItem("1/4 拍");
                g4.addActionListener(ev -> sliceTrackByGrid(t, 1.0));
                gridMenu.add(g16); gridMenu.add(g8); gridMenu.add(g4);
                m.add(gridMenu);
            } else {
                JMenuItem miMap = new JMenuItem("切片映射编辑…");
                miMap.setToolTipText("批量编辑切片映射：整体移调 ±12、删除选中切片、重置映射（琴键 36 起重排）、试听切片");
                miMap.addActionListener(ev -> openSliceMapDialog(t));
                m.add(miMap);
                JMenuItem miUn = new JMenuItem("恢复为普通采样轨");
                miUn.setToolTipText("撤销切片，恢复整段采样按音高变速播放（切片数据不删除，仅还原模式）");
                miUn.addActionListener(ev -> { t.slices = null; refreshTrackList(); roll.repaint(); });
                m.add(miUn);
            }
            m.addSeparator();
        }
        JMenuItem miDel = new JMenuItem("删除该音轨");
        miDel.addActionListener(ev -> {
            if (tracks.size() <= 1) { JOptionPane.showMessageDialog(this, "至少保留一条音轨", "编曲台", JOptionPane.INFORMATION_MESSAGE); return; }
            tracks.remove(t);
            if (selTrack == t) selTrack = tracks.get(0);
            refreshTrackList();
            roll.repaint();
        });
        m.add(miDel);
        m.show((java.awt.Component) e.getSource(), e.getX(), e.getY());
    }

    /* ==================== D5 精简波形编辑器：波形缩放 / 片段裁剪 / 淡入淡出 ==================== */
    private void openWaveEditor(final Track t) {
        if (t == null || t.audioFile == null) return;
        stopPlay();
        ensureWave(t);
        if (t.waveFull == null || t.audioDurS <= 0) {
            JOptionPane.showMessageDialog(this, "无法读取音频波形（文件缺失或格式不支持）", "波形编辑", JOptionPane.ERROR_MESSAGE);
            return;
        }
        final double durS = t.audioDurS;
        java.awt.Window owner = javax.swing.SwingUtilities.getWindowAncestor(this);
        final JDialog dlg = new JDialog(owner, "波形编辑 · " + t.name, Dialog.ModalityType.MODELESS);
        dlg.setSize(760, 500);
        dlg.setLocationRelativeTo(owner);
        dlg.setBackground(BG2);

        JPanel root = new JPanel(new BorderLayout(0, 8));
        root.setBackground(BG2);
        root.setBorder(new EmptyBorder(14, 16, 12, 16));

        JLabel head = new JLabel("波形编辑器 · " + t.name + "（总时长 " + String.format("%.1f", durS) + " 秒，拖金色竖线调裁剪，拖空白建选区做区域编辑）");
        head.setFont(new Font("Microsoft YaHei", Font.BOLD, 13));
        head.setForeground(TEXT);
        root.add(head, BorderLayout.NORTH);

        /* 编辑状态（秒） */
        final double[] ts = { Math.max(0, t.trimStart) };
        final double[] te = { t.trimEnd < 0 ? durS : Math.min(durS, t.trimEnd) };
        final double[] fi = { Math.max(0, t.fadeInS) };
        final double[] fo = { Math.max(0, t.fadeOutS) };
        final int[] zoomV = { 4 };
        final int[] dragEdge = { -1 };    /* 0=拖起点线 / 1=拖终点线 */
        /* 4.0 波形专业版：选区（秒）+ 区域编辑副本（应用时才写回轨道） */
        final double[] selS = { -1 }, selE = { -1 };
        final boolean[] selDragging = { false };
        final List<RegionEdit> regions = new ArrayList<>(t.regions);
        final JLabel info = new JLabel(" ");
        info.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        info.setForeground(SUB);

        /* 滑块与同步器（提前到波形组件之前声明：拖拽回调需要引用） */
        final JSlider zs = new JSlider(1, 20, zoomV[0]);
        final JSlider cs = new JSlider(0, 10000, (int) (ts[0] / durS * 10000));
        final JSlider ce = new JSlider(0, 10000, (int) (te[0] / durS * 10000));
        final JSlider fis = new JSlider(0, 10000, (int) (fi[0] / durS * 10000));
        final JSlider fos = new JSlider(0, 10000, (int) (fo[0] / durS * 10000));
        for (JSlider s : new JSlider[]{ zs, cs, ce, fis, fos }) darkSlider(s);
        final boolean[] updating = { false };
        final JPanel[] waveHolder = new JPanel[1];   /* 波形面板占位：sync 回调需 repaint，避免循环引用 */
        final Runnable updateInfo = () -> info.setText(String.format("有效片段 %.2f ~ %.2f s（长 %.2f s） · 淡入 %.2f s · 淡出 %.2f s · 区域编辑 %d 个", ts[0], te[0], te[0] - ts[0], fi[0], fo[0], regions.size()));
        final Runnable syncSliders = () -> {
            updating[0] = true;
            cs.setValue((int) (ts[0] / durS * 10000));
            ce.setValue((int) (te[0] / durS * 10000));
            fis.setValue((int) (fi[0] / durS * 10000));
            fos.setValue((int) (fo[0] / durS * 10000));
            updateInfo.run();
            updating[0] = false;
        };
        final Runnable syncFromSliders = () -> {
            if (updating[0]) return;
            ts[0] = Math.min(cs.getValue() / 10000.0 * durS, te[0] - 0.1);
            te[0] = Math.max(ce.getValue() / 10000.0 * durS, ts[0] + 0.1);
            fi[0] = Math.min(fis.getValue() / 10000.0 * durS, te[0] - ts[0]);
            fo[0] = Math.min(fos.getValue() / 10000.0 * durS, te[0] - ts[0]);
            if (waveHolder[0] != null) waveHolder[0].repaint();
            updateInfo.run();
        };
        /* 波形显示区 */
        JPanel wavePanel = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                int W = getWidth(), H = getHeight();
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(BG0);
                g2.fillRect(0, 0, W, H);
                g2.setColor(LINE2);
                g2.drawRect(0, 0, W - 1, H - 1);
                if (t.waveFull == null || t.waveFull.length == 0 || durS <= 0) { g2.dispose(); return; }
                int n = t.waveFull.length;
                int midY = H / 2;
                int half = Math.max(2, H / 2 - 6);
                half = Math.max(2, half * Math.min(20, Math.max(1, zoomV[0])) / 4);
                if (half > H / 2 - 6) half = H / 2 - 6;
                double t0 = Math.max(0, Math.min(1, ts[0] / durS));
                double t1 = Math.max(0, Math.min(1, te[0] / durS));
                if (t1 < t0) t1 = t0;
                int ix0 = (int) (W * t0), ix1 = (int) (W * t1);
                /* 波形（裁剪区灰暗） */
                for (int x = 0; x < W; x++) {
                    int idx = x * n / Math.max(1, W);
                    if (idx < 0 || idx >= n) continue;
                    int v = Math.max(1, (int) (t.waveFull[idx] / 10000.0 * half));
                    boolean trim = x < ix0 || x > ix1;
                    g2.setColor(trim ? new Color(75, 79, 90) : t.color);
                    g2.drawLine(x, midY - v, x, midY + v);
                }
                /* 淡入淡出遮罩 */
                int fwIn = (int) (W * (fi[0] / durS)), fwOut = (int) (W * (fo[0] / durS));
                if (fwIn > 0) for (int x = 0; x < fwIn && ix0 + x < ix1; x++) {
                    int a = 225 - 225 * x / Math.max(1, fwIn);
                    g2.setColor(new Color(10, 12, 16, a));
                    g2.drawLine(ix0 + x, 0, ix0 + x, H);
                }
                if (fwOut > 0) for (int x = 0; x < fwOut && ix1 - 1 - x > ix0; x++) {
                    int a = 225 * x / Math.max(1, fwOut);
                    g2.setColor(new Color(10, 12, 16, a));
                    g2.drawLine(ix1 - 1 - x, 0, ix1 - 1 - x, H);
                }
                /* 4.0 波形专业版：区域编辑覆盖（静音深黑遮罩 / 增益淡绿条 + 边界线） */
                for (RegionEdit r : regions) {
                    int rx0 = (int) (W * r.start / durS), rx1 = (int) (W * r.end / durS);
                    rx1 = Math.max(rx0 + 2, rx1);
                    if (r.gain <= 0.01) g2.setColor(new Color(0, 0, 0, 105));
                    else g2.setColor(new Color(0xB6, 0xFF, 0x5C, 42));
                    g2.fillRect(rx0, 0, rx1 - rx0, H);
                    g2.setColor(new Color(0xB6, 0xFF, 0x5C, 210));
                    g2.drawLine(rx0, 0, rx0, H);
                    g2.drawLine(rx1, 0, rx1, H);
                }
                /* 4.0 波形专业版：当前选区矩形（半透明白 + 白色描边） */
                if (selS[0] >= 0 && selE[0] >= 0 && selE[0] > selS[0]) {
                    int sx0 = (int) (W * selS[0] / durS), sx1 = (int) (W * selE[0] / durS);
                    g2.setColor(new Color(255, 255, 255, 34));
                    g2.fillRect(sx0, 0, Math.max(2, sx1 - sx0), H);
                    g2.setColor(new Color(255, 255, 255, 230));
                    g2.drawRect(sx0, 0, Math.max(2, sx1 - sx0), H - 1);
                    g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                    g2.drawString("选区 " + String.format("%.2f", selS[0]) + " ~ " + String.format("%.2f", selE[0]) + "s（长 %.2f s）", sx0 + 4, H - 6);
                }
                /* 选区竖线 + 标签 */
                g2.setColor(GOLD);
                g2.setStroke(new BasicStroke(1.6f));
                g2.drawLine(ix0, 0, ix0, H);
                g2.drawLine(ix1, 0, ix1, H);
                g2.setStroke(new BasicStroke(1.0f));
                g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                g2.setColor(GOLD);
                g2.drawString("起 " + String.format("%.2f", ts[0]) + "s", ix0 + 5, 14);
                g2.drawString("止 " + String.format("%.2f", te[0]) + "s", Math.max(0, ix1 - 56), 14);
                g2.dispose();
            }
        };
        waveHolder[0] = wavePanel;
        wavePanel.setPreferredSize(new Dimension(700, 210));
        wavePanel.setBackground(BG0);
        wavePanel.addMouseWheelListener(e -> {
            if (!e.isControlDown()) return;
            zoomV[0] = Math.max(1, Math.min(20, zoomV[0] + (e.getWheelRotation() > 0 ? -1 : 1)));
            info.setText("波形垂直缩放 " + zoomV[0] + "x（Ctrl+滚轮）");
            wavePanel.repaint();
        });
        wavePanel.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                int W = wavePanel.getWidth();
                int ix0 = (int) (W * ts[0] / durS), ix1 = (int) (W * te[0] / durS);
                if (Math.abs(e.getX() - ix0) < 7) dragEdge[0] = 0;
                else if (Math.abs(e.getX() - ix1) < 7) dragEdge[0] = 1;
                else {   /* 4.0 波形专业版：远离裁剪竖线 → 拖空白建选区 */
                    dragEdge[0] = -1;
                    double b = Math.max(0, Math.min(durS, e.getX() * durS / Math.max(1, W)));
                    selS[0] = b; selE[0] = b;
                    selDragging[0] = true;
                }
            }
            @Override public void mouseReleased(MouseEvent e) {
                dragEdge[0] = -1;
                if (selDragging[0]) {
                    selDragging[0] = false;
                    if (selE[0] - selS[0] < 0.03) { selS[0] = -1; selE[0] = -1; }   /* 点击而非拖动 → 取消选区 */
                    wavePanel.repaint();
                }
            }
        });
        wavePanel.addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                int W = wavePanel.getWidth();
                double b = Math.max(0, Math.min(durS, e.getX() * durS / Math.max(1, W)));
                if (dragEdge[0] >= 0) {
                    if (dragEdge[0] == 0) ts[0] = Math.min(b, te[0] - 0.1);
                    else te[0] = Math.max(b, ts[0] + 0.1);
                    syncSliders.run();
                    wavePanel.repaint();
                    return;
                }
                if (selDragging[0]) {   /* 4.0 波形专业版：扩展选区 */
                    selE[0] = b;
                    wavePanel.repaint();
                }
            }
        });
        root.add(wavePanel, BorderLayout.CENTER);

        /* 控件区：缩放 / 裁剪起止 / 淡入淡出（滑块已在上方声明） */
        JPanel ctl = new JPanel(new GridLayout(5, 2, 10, 6));
        ctl.setOpaque(false);
        ctl.add(sliderRow("波形缩放", "Ctrl+滚轮 或滑块（1-20x）", zs));
        ctl.add(sliderRow("裁剪起点", "拖金色竖线或滑块（0-100%）", cs));
        ctl.add(sliderRow("裁剪终点", "拖金色竖线或滑块（0-100%）", ce));
        ctl.add(sliderRow("淡入时长", "从裁剪起点渐入，防爆音", fis));
        ctl.add(sliderRow("淡出时长", "到裁剪终点渐出，防爆音", fos));
        javax.swing.event.ChangeListener cl = e -> { if (e.getSource() == zs) { zoomV[0] = zs.getValue(); wavePanel.repaint(); } else syncFromSliders.run(); };
        zs.addChangeListener(cl); cs.addChangeListener(cl); ce.addChangeListener(cl); fis.addChangeListener(cl); fos.addChangeListener(cl);
        syncSliders.run();

        /* 底部：试听 / 应用 / 关闭 */
        JPanel foot = new JPanel(new BorderLayout(8, 0));
        foot.setOpaque(false);
        foot.add(info, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        final javax.sound.sampled.Clip[] pClip = new javax.sound.sampled.Clip[1];
        JButton preview = new JButton("试听片段");
        darkButton(preview);
        preview.setToolTipText("按当前裁剪与淡入淡出播放片段（最多 30 秒），不修改任何文件");
        JButton ok = new JButton("应用并关闭");
        darkButton(ok);
        ok.setToolTipText("保存裁剪/淡入淡出到音频轨（可 Ctrl+Z 撤销），原始文件不变");
        JButton close = new JButton("关闭");
        darkButton(close);
        btns.add(preview); btns.add(ok); btns.add(close);
        foot.add(btns, BorderLayout.EAST);
        /* 4.0 波形专业版：区域编辑按钮行（选区静音 / 增益 / 交叉淡化） */
        JPanel regionBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        regionBar.setOpaque(false);
        JButton bSilence = new JButton("区域静音");
        bSilence.setToolTipText("把当前选区设为静音（选区外不变）");
        darkButton(bSilence);
        JButton bGainDn = new JButton("增益−3dB");
        bGainDn.setToolTipText("选区内整体增益 −3dB（已有区域累减，最低 −24dB）");
        darkButton(bGainDn);
        JButton bGainUp = new JButton("增益+3dB");
        bGainUp.setToolTipText("选区内整体增益 +3dB（已有区域累加，最高 +12dB）");
        darkButton(bGainUp);
        JButton bXFade = new JButton("交叉淡化");
        bXFade.setToolTipText("对选区应用交叉淡化：前 10% 渐入、后 10% 渐出，过渡不爆音");
        darkButton(bXFade);
        JButton bClearReg = new JButton("清除区域内效果");
        bClearReg.setToolTipText("移除与当前选区重叠的全部区域编辑，恢复原音");
        darkButton(bClearReg);
        JButton bClearSel = new JButton("清除选区");
        bClearSel.setToolTipText("取消当前选区");
        darkButton(bClearSel);
        regionBar.add(new JLabel("区域编辑："));
        regionBar.add(bSilence); regionBar.add(bGainDn); regionBar.add(bGainUp);
        regionBar.add(bXFade); regionBar.add(bClearReg); regionBar.add(bClearSel);
        bSilence.addActionListener(e -> {
            if (selS[0] < 0 || selE[0] <= selS[0]) { info.setText("请先在波形上拖出选区（左键拖空白）"); return; }
            RegionEdit r = new RegionEdit(selS[0], selE[0]); r.gain = 0;
            regions.add(r);
            updateInfo.run(); wavePanel.repaint();
        });
        bGainDn.addActionListener(e -> adjustRegionGain(regions, selS, selE, 0.7079, info, wavePanel));
        bGainUp.addActionListener(e -> adjustRegionGain(regions, selS, selE, 1.4125, info, wavePanel));
        bXFade.addActionListener(e -> {
            if (selS[0] < 0 || selE[0] <= selS[0]) { info.setText("请先在波形上拖出选区（左键拖空白）"); return; }
            RegionEdit r = new RegionEdit(selS[0], selE[0]); r.gain = 1.0; r.fadeIn = 0.1; r.fadeOut = 0.1;
            regions.add(r);
            updateInfo.run(); wavePanel.repaint();
        });
        bClearReg.addActionListener(e -> {
            if (selS[0] < 0 || selE[0] <= selS[0]) { info.setText("请先框选要清除的区域范围"); return; }
            regions.removeIf(r -> r.end > selS[0] && r.start < selE[0]);
            updateInfo.run(); wavePanel.repaint();
        });
        bClearSel.addActionListener(e -> { selS[0] = -1; selE[0] = -1; wavePanel.repaint(); });

        JPanel southWrap = new JPanel(new BorderLayout(0, 6));
        southWrap.setOpaque(false);
        southWrap.add(ctl, BorderLayout.NORTH);
        southWrap.add(regionBar, BorderLayout.CENTER);
        southWrap.add(foot, BorderLayout.SOUTH);
        root.add(southWrap, BorderLayout.SOUTH);

        dlg.setContentPane(root);

        preview.addActionListener(e -> {
            if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; }
            try {
                java.io.File f = new java.io.File(t.audioFile);
                javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(f);
                javax.sound.sampled.AudioFormat outFmt = new javax.sound.sampled.AudioFormat(SR, 16, 2, true, false);
                javax.sound.sampled.AudioInputStream conv = AudioSystem.getAudioInputStream(outFmt, ais);
                java.io.ByteArrayOutputStream bout = new java.io.ByteArrayOutputStream();
                byte[] tmp = new byte[8192]; int nn;
                while ((nn = conv.read(tmp, 0, tmp.length)) > 0) bout.write(tmp, 0, nn);
                conv.close();
                byte[] data = bout.toByteArray();
                int totalS = data.length / 4;
                int segStart = (int) Math.min(totalS - 1, Math.max(0, ts[0] * SR));
                int segLen = (int) Math.max(0, (te[0] - ts[0]) * SR);
                if (segLen <= 0) return;
                int playLen = Math.min(segLen, SR * 30);
                byte[] out = new byte[playLen * 4];
                int fInS = (int) (fi[0] * SR), fOutS = (int) (fo[0] * SR);
                for (int i = 0; i < playLen; i++) {
                    int di = segStart + i;
                    short l = (short) ((data[di * 4] & 0xFF) | ((data[di * 4 + 1] & 0xFF) << 8));
                    short r = (short) ((data[di * 4 + 2] & 0xFF) | ((data[di * 4 + 3] & 0xFF) << 8));
                    double g = 1.0;
                    g *= regionGainAt(t, di / (double) SR);   /* 4.0 波形专业版：区域编辑同步作用于试听 */
                    if (i < fInS && fInS > 0) g = g * i / (double) fInS;
                    if (i >= segLen - fOutS && fOutS > 0) g = g * (segLen - i) / (double) fOutS;
                    out[i * 4] = (byte) (l & 0xFF); out[i * 4 + 1] = (byte) ((l >> 8) & 0xFF);
                    out[i * 4 + 2] = (byte) (r & 0xFF); out[i * 4 + 3] = (byte) ((r >> 8) & 0xFF);
                }
                javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(SR, 16, 2, true, false);
                javax.sound.sampled.Clip clip = javax.sound.sampled.AudioSystem.getClip();
                clip.open(fmt, out, 0, out.length);
                pClip[0] = clip;
                clip.addLineListener(ev -> { if (ev.getType() == javax.sound.sampled.LineEvent.Type.STOP) { try { clip.close(); } catch (Exception ignored) {} } });
                clip.start();
                info.setText("试听中（当前裁剪+淡入淡出，最多 30 秒）…");
            } catch (Exception ex) {
                info.setText("试听失败：" + ex.getMessage());
            }
        });
        ok.addActionListener(e -> {
            if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; }
            pushUndo();
            t.trimStart = ts[0];
            t.trimEnd = te[0];
            t.fadeInS = Math.min(fi[0], te[0] - ts[0]);
            t.fadeOutS = Math.min(fo[0], te[0] - ts[0]);
            t.regions = regions;   /* 4.0 波形专业版：区域编辑随应用写回轨道（快照隔离：赋值新列表引用） */
            dlg.dispose();
            posLabel.setText("波形已更新：「" + t.name + "」 裁剪 " + String.format("%.2f", ts[0]) + "~" + String.format("%.2f", te[0]) + "s · 淡入 " + String.format("%.1f", t.fadeInS) + "s · 淡出 " + String.format("%.1f", t.fadeOutS) + "s · 区域编辑 " + t.regions.size() + " 个");
            roll.repaint();
        });
        close.addActionListener(e -> { if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; } dlg.dispose(); });
        dlg.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowClosed(java.awt.event.WindowEvent e) { if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; } }
        });
        dlg.setVisible(true);
    }

    /** 4.0 波形专业版：取原文件时刻 sec 的区域编辑增益（静音/增益/交叉淡化），多区域重叠相乘累积 */
    private double regionGainAt(Track t, double sec) {
        if (t.regions == null || t.regions.isEmpty()) return 1.0;
        double g = 1.0;
        for (RegionEdit r : t.regions) {
            if (sec >= r.start && sec < r.end) {
                double pos = (sec - r.start) / Math.max(1e-9, r.end - r.start);
                double fiF = r.fadeIn > 0 ? Math.min(1, pos / Math.min(1, r.fadeIn)) : 1;
                double foF = r.fadeOut > 0 ? Math.min(1, (1 - pos) / Math.min(1, r.fadeOut)) : 1;
                g *= r.gain * fiF * foF;
            }
        }
        return g;
    }

    /** 4.0 波形专业版：选区区域增益 ±3dB（与选区重叠的 region 累乘，无则新建，钳制 -24dB ~ +12dB） */
    private void adjustRegionGain(java.util.List<RegionEdit> regions, double[] selS, double[] selE, double factor, JLabel info, JPanel wavePanel) {
        if (selS[0] < 0 || selE[0] <= selS[0]) { info.setText("请先在波形上拖出选区（左键拖空白）"); return; }
        boolean hit = false;
        for (RegionEdit r : regions) {
            if (r.end > selS[0] && r.start < selE[0]) {
                r.gain = Math.max(0.0625, Math.min(4.0, r.gain * factor));
                hit = true;
            }
        }
        if (!hit) {
            RegionEdit r = new RegionEdit(selS[0], selE[0]);
            r.gain = Math.max(0.0625, Math.min(4.0, factor));
            regions.add(r);
        }
        info.setText(String.format("已调整选区内增益 %s（%.1f dB），当前区域编辑 %d 个", factor > 1 ? "+3dB" : "-3dB", 20 * Math.log10(factor), regions.size()));
        wavePanel.repaint();
    }

    /** 音频自动对齐工程 BPM：读取原曲 BPM → 算比例 → 相位声码器拉伸 → 替换音频块（缓存复用 + undo） */
    private void stretchAudioToBpm(final Track t) {
        if (t == null || t.audioFile == null) return;
        String src = t.srcPath != null ? t.srcPath : t.audioFile;
        double srcBpm = readMetaBpm(src);
        if (srcBpm <= 0) {
            JOptionPane.showMessageDialog(this,
                    "未找到这首歌的 BPM（" + new java.io.File(src).getName() + "）。\n"
                            + "请在歌库先分析 BPM/调性：右键歌曲→智能和弦识别，或等待后台自动批量分析完成。",
                    "对齐工程BPM", JOptionPane.WARNING_MESSAGE);
            return;
        }
        double rate = bpm / srcBpm;
        if (rate < 0.6 || rate > 1.7) {
            int r = JOptionPane.showConfirmDialog(this,
                    "拉伸比例 " + String.format("%.2f", rate) + "（原曲 " + (int) Math.round(srcBpm)
                            + " BPM → 工程 " + bpm + " BPM）超出 0.6–1.7 安全范围，\n人声可能明显损失音质。仍要继续？",
                    "对齐工程BPM", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (r != JOptionPane.OK_OPTION) return;
        }
        final java.io.File outWav = stretchCacheFile(src, bpm);
        if (!outWav.exists()) {
            final double fRate = rate;
            showStatus("音频时间拉伸中（变速不变调 ×" + String.format("%.2f", fRate) + "）…", 0);
            new SwingWorker<java.io.File, Void>() {
                @Override protected java.io.File doInBackground() {
                    try {
                        java.util.List<String> cmd = new java.util.ArrayList<>();
                        cmd.add(detectNumpyPython());
                        cmd.add(stretchScriptPath());
                        cmd.add("--in"); cmd.add(t.audioFile);
                        cmd.add("--rate"); cmd.add(String.valueOf(fRate));
                        cmd.add("--out"); cmd.add(outWav.getAbsolutePath());
                        ProcessBuilder pb = new ProcessBuilder(cmd);
                        pb.redirectErrorStream(true);
                        Process p = pb.start();
                        byte[] tmp = new byte[8192];
                        java.io.InputStream is = p.getInputStream();
                        while (is.read(tmp) > 0) {}
                        p.waitFor();
                        return p.exitValue() == 0 && outWav.exists() ? outWav : null;
                    } catch (Exception ex) { return null; }
                }
                @Override protected void done() {
                    try {
                        java.io.File f = get();
                        if (f == null) {
                            showStatus("时间拉伸失败（Python/numpy 或音频异常），原音频已保留未丢失", 2);
                            JOptionPane.showMessageDialog(ComposerPanel.this,
                                    "时间拉伸失败（Python/numpy 或音频异常），原音频已保留未丢失",
                                    "对齐工程BPM", JOptionPane.ERROR_MESSAGE);
                            return;
                        }
                        applyStretched(t, f, srcBpm);
                    } catch (Exception ex) {
                        JOptionPane.showMessageDialog(ComposerPanel.this,
                                "时间拉伸异常：" + ex.getMessage(), "对齐工程BPM", JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
        } else {
            applyStretched(t, outWav, srcBpm);   /* 缓存命中：秒加载 */
        }
    }

    /** 应用拉伸结果：替换音频块、贴齐 0 拍起点、按新时长扩展小节、刷新波形（操作前 pushUndo） */
    private void applyStretched(Track t, java.io.File newWav, double srcBpm) {
        pushUndo();
        t.audioFile = newWav.getAbsolutePath();
        t.audioStart = 0;                       /* 自动对齐工程 0 拍起点 */
        t.wavePeaks = null;                     /* 波形缓存失效，重载 */
        t.waveFull = null; t.audioDurS = 0;     /* D5 全波形缓存失效 */
        ensureWave(t);                          /* D5 重新预载 */
        double secs = wavSecs(newWav);
        int needBeats = Math.max((int) totalBeats, (int) Math.ceil(secs * bpm / 60.0 / 8.0) * 8);
        if (needBeats > 2048) needBeats = 2048;
        if (needBeats > totalBeats) {
            totalBeats = needBeats;
            roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
            roll.revalidate();
        }
        refreshTrackList();
        roll.repaint();
        showStatus("音频已对齐工程 BPM：" + (int) Math.round(srcBpm) + " → " + bpm
                + "（拉伸后 " + String.format("%.1f", secs) + " 秒，Ctrl+Z 可撤销）", 0);
    }

    /** 拉伸缓存文件：audio_stretch/<原曲md5>_<目标BPM>.wav，同曲同目标 BPM 秒加载 */
    private java.io.File stretchCacheFile(String srcPath, int targetBpm) {
        java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\audio_stretch");
        if (!dir.exists()) dir.mkdirs();
        return new java.io.File(dir, md5Hex(srcPath) + "_" + targetBpm + ".wav");
    }

    /** 读 music_meta.json 缓存的原曲 BPM（歌库自动分析/和弦识别落盘的数据） */
    private double readMetaBpm(String path) {
        try {
            java.io.File f = new java.io.File(System.getProperty("user.dir") + "\\music_meta.json");
            if (!f.exists()) return 0;
            String json = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            com.google.gson.JsonObject root = new com.google.gson.JsonParser().parse(json).getAsJsonObject();
            if (root.has("items")) {
                for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                    com.google.gson.JsonObject o = el.getAsJsonObject();
                    if (o.has("path") && o.get("path").getAsString().equalsIgnoreCase(path)
                            && o.has("bpm") && o.get("bpm").getAsDouble() > 0) {
                        return o.get("bpm").getAsDouble();
                    }
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /** 读 WAV 时长（秒） */
    private double wavSecs(java.io.File wav) {
        try {
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(wav);
            double s = ais.getFrameLength() / (double) ais.getFormat().getFrameRate();
            ais.close();
            return s;
        } catch (Exception e) { return 0; }
    }

    /** MD5 hex（与歌库缓存同口径：md5Hex(路径)） */
    private static String md5Hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { return Integer.toHexString(s.hashCode()); }
    }

    /** 定位 time_stretch.py（程序目录 / 工作目录 / 打包版 app\src\python） */
    private static String stretchScriptPath() {
        String[] cands = {
                AppPaths.script("time_stretch.py"),
                System.getProperty("user.dir") + "\\app\\src\\python\\time_stretch.py",
                System.getProperty("user.dir") + "\\src\\python\\time_stretch.py" };
        for (String c : cands) if (new java.io.File(c).exists()) return c;
        return cands[0];
    }

    /** 探测带 numpy 的 Python 解释器（AppPaths 统一候选，纯本地，不联网） */
    private static String detectNumpyPython() {
        for (String c : AppPaths.pythonCandidates()) {
            try {
                Process p = new ProcessBuilder(c, "-c", "import numpy").redirectErrorStream(true).start();
                if (p.waitFor() == 0) return c;
            } catch (Exception ignored) {}
        }
        return "python";
    }

    /** 读取音频轨 WAV 生成迷你波形峰值（128 段，用于音轨面板波形显示） */
    /** D5 预载音频轨波形缓存与时长（音频轨添加/拉伸/打开工程后调用，避免绘制时 IO 卡顿） */
    private void ensureWave(Track t) {
        if (t == null || t.audioFile == null) return;
        if (t.audioDurS <= 0) t.audioDurS = wavSecs(new java.io.File(t.audioFile));
        if (t.waveFull == null) t.waveFull = loadWaveFull(t.audioFile);
    }

    /** D5 全波形峰值缓存（2048 段 0-10000），供卷帘波形绘制与波形编辑器 */
    private int[] loadWaveFull(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return null;
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(f);
            javax.sound.sampled.AudioFormat fmt = ais.getFormat();
            int ch = Math.max(1, fmt.getChannels());
            int bits = fmt.getSampleSizeInBits();
            int step = Math.max(1, bits / 8) * ch;
            byte[] tmp = new byte[65536];
            int[] peaks = new int[2048];
            int seg = 0, maxV = 0, total = 0;
            while (true) {
                int n = ais.read(tmp, 0, tmp.length);
                if (n <= 0) break;
                for (int i = 0; i + step - 1 < n; i += step) {
                    int v;
                    if (bits <= 8) v = (tmp[i] & 0xFF) << 8;
                    else v = Math.abs((int) (short) ((tmp[i] & 0xFF) | ((tmp[i + 1] & 0xFF) << 8)));
                    if (v > maxV) maxV = v;
                    if (++total >= 16384) {
                        if (seg < 2048) peaks[seg++] = maxV;
                        total = 0; maxV = 0;
                    }
                }
            }
            ais.close();
            for (int i = 0; i < peaks.length; i++) peaks[i] = (int) (peaks[i] / 32768.0 * 10000);
            return peaks;
        } catch (Exception e) { return null; }
    }

    private int[] loadWavePeaks(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return null;
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(f);
            javax.sound.sampled.AudioFormat fmt = ais.getFormat();
            int ch = Math.max(1, fmt.getChannels());
            int bits = fmt.getSampleSizeInBits();
            int step = Math.max(1, bits / 8) * ch;
            byte[] tmp = new byte[65536];
            int[] peaks = new int[128];
            int seg = 0, maxV = 0, total = 0;
            while (true) {
                int n = ais.read(tmp, 0, tmp.length);
                if (n <= 0) break;
                for (int i = 0; i + step - 1 < n; i += step) {
                    int v;
                    if (bits <= 8) v = (tmp[i] & 0xFF) << 8;
                    else v = Math.abs((int) (short) ((tmp[i] & 0xFF) | ((tmp[i + 1] & 0xFF) << 8)));
                    if (v > maxV) maxV = v;
                    if (++total >= 2048) {
                        if (seg < 128) peaks[seg++] = maxV;
                        total = 0; maxV = 0;
                    }
                }
            }
            ais.close();
            for (int i = 0; i < peaks.length; i++) peaks[i] = (int) (peaks[i] / 32768.0 * 10000);
            return peaks;
        } catch (Exception e) { return null; }
    }

    /** 每轨插入效果器设置对话框：EQ 低/高 + 延迟回声/反馈 */
    private void showFxDialog(Track t) {
        JPanel p = new JPanel(new GridLayout(4, 1, 4, 8));
        p.setBackground(BG);
        JSlider low = new JSlider(-6, 6, (int) t.eqLow);
        JSlider high = new JSlider(-6, 6, (int) t.eqHigh);
        JSlider dly = new JSlider(0, 500, (int) t.delayMs);
        JSlider fb = new JSlider(0, 60, (int) (t.delayFb * 100));
        for (JSlider s : new JSlider[]{ low, high, dly, fb }) darkSlider(s);
        p.add(sliderRow("低频 EQ", "（-6..+6 dB，调厚度/闷亮）", low));
        p.add(sliderRow("高频 EQ", "（-6..+6 dB，调亮度/清脆）", high));
        p.add(sliderRow("延迟回声", "（0..500 ms，山谷/空间感）", dly));
        p.add(sliderRow("延迟反馈", "（0..60%，回声重复次数）", fb));
        int r = JOptionPane.showConfirmDialog(this, p, "效果器 · " + t.name, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r == JOptionPane.OK_OPTION) {
            t.eqLow = low.getValue(); t.eqHigh = high.getValue();
            t.delayMs = dly.getValue(); t.delayFb = fb.getValue() / 100.0;
            posLabel.setText("效果已更新：「" + t.name + "」");
            roll.repaint();
        }
    }

    private JPanel sliderRow(String name, String tip, JSlider s) {
        JPanel r = new JPanel(new BorderLayout(6, 0));
        r.setOpaque(false);
        JLabel l = new JLabel(name);
        l.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        l.setForeground(TEXT);
        l.setToolTipText(tip);
        r.add(l, BorderLayout.WEST);
        r.add(s, BorderLayout.CENTER);
        return r;
    }

    /* ==================== 工程快照（撤销 + 保存/打开共用） ==================== */
    private java.util.ArrayDeque<com.google.gson.JsonObject> undoStack = new java.util.ArrayDeque<>();
    private java.util.ArrayDeque<com.google.gson.JsonObject> redoStack = new java.util.ArrayDeque<>();
    private static final int UNDO_LIMIT = 500;   /* 4.0 大5：无限层级撤销栈（内存保护上限 500 步） */
    private String lastUndoTag = null;           /* 4.0 大5：分组撤销——连续同类操作合并为一步 */
    private long lastUndoTime = 0;
    private java.util.List<Note> clipNotes = new ArrayList<>();   /* 音符剪贴板 */
    /* 4.0 大4/小4：工程元数据 + 打开版本（ere3.0 旧工程保存时升级另存 4.0） */
    private String projectName = "未命名工程";
    private String projectArtist = "";
    private String projectNote = "";
    private double openedVersion = 4.0;

    /** 当前工程 → JSON 快照 */
    private com.google.gson.JsonObject snapshot() {
        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        root.addProperty("bpm", bpm);
        root.addProperty("totalBeats", totalBeats);
        com.google.gson.JsonArray tm = new com.google.gson.JsonArray();
        for (double[] p : tempoMap) {
            com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
            pt.add(p[0]); pt.add(p[1]);
            tm.add(pt);
        }
        root.add("tempoMap", tm);
        com.google.gson.JsonArray trs = new com.google.gson.JsonArray();
        for (Track t : tracks) {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("name", t.name);
            o.addProperty("instrument", t.instrument);
            o.addProperty("volume", t.volume);
            o.addProperty("solo", t.solo);
            o.addProperty("mute", t.mute);
            o.addProperty("pan", t.pan);
            o.addProperty("reverb", t.reverb);
            o.addProperty("color", String.format("#%02X%02X%02X", t.color.getRed(), t.color.getGreen(), t.color.getBlue()));
            if (t.audioFile != null) o.addProperty("audioFile", t.audioFile);
            if (t.srcPath != null) o.addProperty("srcPath", t.srcPath);
            o.addProperty("audioStart", t.audioStart);
            if (t.sampleFile != null) o.addProperty("sampleFile", t.sampleFile);
            if (t.slices != null && !t.slices.isEmpty()) {   /* 4.0 采样器2.0：切片随工程保存 */
                com.google.gson.JsonArray sls = new com.google.gson.JsonArray();
                for (SampleSlice x : t.slices) {
                    com.google.gson.JsonObject so = new com.google.gson.JsonObject();
                    so.addProperty("s", x.start);
                    so.addProperty("e", x.end);
                    so.addProperty("k", x.key);
                    sls.add(so);
                }
                o.add("slices", sls);
            }
            com.google.gson.JsonArray ns = new com.google.gson.JsonArray();
            for (Note n : t.notes) {
                com.google.gson.JsonObject nn = new com.google.gson.JsonObject();
                nn.addProperty("s", n.start);
                nn.addProperty("d", n.dur);
                nn.addProperty("p", n.pitch);
                nn.addProperty("vel", n.vel);
                ns.add(nn);
            }
            o.add("notes", ns);
            com.google.gson.JsonArray ev = new com.google.gson.JsonArray();
            for (double[] p : t.volEnv) {
                com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
                pt.add(p[0]); pt.add(p[1]);
                ev.add(pt);
            }
            o.add("volEnv", ev);
            com.google.gson.JsonArray pe = new com.google.gson.JsonArray();   /* C1 声像自动化 */
            for (double[] p : t.panEnv) {
                com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
                pt.add(p[0]); pt.add(p[1]);
                pe.add(pt);
            }
            o.add("panEnv", pe);
            o.addProperty("collapsed", t.collapsed);   /* 3.0 折叠状态 */
            o.addProperty("eqLow", t.eqLow);
            o.addProperty("eqHigh", t.eqHigh);
            o.addProperty("delayMs", t.delayMs);
            o.addProperty("delayFb", t.delayFb);
            o.addProperty("sendReverb", t.sendReverb);   /* C5 效果总线发送量 */
            o.addProperty("sendDelay", t.sendDelay);
            com.google.gson.JsonArray cbs = new com.google.gson.JsonArray();   /* 和弦识别块（标签+试听） */
            for (ChordBlock cb : t.chordBlocks) {
                com.google.gson.JsonObject c = new com.google.gson.JsonObject();
                c.addProperty("beat", cb.beat);
                c.addProperty("durBeats", cb.durBeats);
                c.addProperty("name", cb.name);
                c.addProperty("lowConf", cb.lowConf);
                cbs.add(c);
            }
            o.add("chordBlocks", cbs);
            if (t.audioBundle != null) o.addProperty("audioBundle", t.audioBundle);   /* .ere 包内映射 */
            if (t.srcBundle != null) o.addProperty("srcBundle", t.srcBundle);
            if (t.sampleBundle != null) o.addProperty("sampleBundle", t.sampleBundle);
            if (t.audioFile != null) {
                o.addProperty("audioFile", t.audioFile);
                o.addProperty("audioStart", t.audioStart);
                o.addProperty("trimStart", t.trimStart);
                o.addProperty("trimEnd", t.trimEnd);
                o.addProperty("fadeInS", t.fadeInS);
                o.addProperty("fadeOutS", t.fadeOutS);
                if (t.regions != null && !t.regions.isEmpty()) {   /* 4.0 波形专业版：区域编辑随工程保存 */
                    com.google.gson.JsonArray rs = new com.google.gson.JsonArray();
                    for (RegionEdit r : t.regions) {
                        com.google.gson.JsonObject ro = new com.google.gson.JsonObject();
                        ro.addProperty("s", r.start);
                        ro.addProperty("e", r.end);
                        ro.addProperty("g", r.gain);
                        ro.addProperty("fi", r.fadeIn);
                        ro.addProperty("fo", r.fadeOut);
                        rs.add(ro);
                    }
                    o.add("regions", rs);
                }
            }
            trs.add(o);
        }
        root.add("tracks", trs);
        com.google.gson.JsonObject ly = new com.google.gson.JsonObject();   /* .ere 布局配置 */
        ly.addProperty("cellW", cellW);
        ly.addProperty("loopA", loopA);
        ly.addProperty("loopB", loopB);
        root.add("layout", ly);
        root.addProperty("version", "4.0");   /* 4.0 大4：工程序列化引擎——ere4.0 分层格式（version/meta/tracks/layout） */
        com.google.gson.JsonObject meta = new com.google.gson.JsonObject();
        meta.addProperty("name", projectName == null ? "未命名工程" : projectName);
        meta.addProperty("artist", projectArtist == null ? "" : projectArtist);
        meta.addProperty("note", projectNote == null ? "" : projectNote);
        root.add("meta", meta);
        root.addProperty("ereVersion", 1);   /* 工程包版本：导入校验兼容 */
        return root;
    }

    /** 记录撤销点（重大操作前调用）——4.0 大5：无限层级 + 分组撤销 */
    private void pushUndo() { pushUndo(null, true); }
    private void pushUndo(String tag) { pushUndo(tag, true); }
    private void pushUndo(String tag, boolean clearRedo) {
        com.google.gson.JsonObject snap = snapshot();
        if (tag != null && tag.equals(lastUndoTag) && System.currentTimeMillis() - lastUndoTime < 3000 && !undoStack.isEmpty()) {
            undoStack.pop();                       /* 连续同类操作（如连续点力度±）合并为一步 */
        }
        undoStack.push(snap);
        while (undoStack.size() > UNDO_LIMIT) undoStack.removeLast();
        if (clearRedo) redoStack.clear();
        lastUndoTag = tag;
        lastUndoTime = System.currentTimeMillis();
    }

    /** 撤销：恢复上一个快照 */
    private void undo() {
        if (undoStack.isEmpty()) {
            JOptionPane.showMessageDialog(this, "没有可撤销的操作", "编曲台", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        redoStack.push(snapshot());          /* 撤销前把当前状态存入重做栈 */
        while (redoStack.size() > UNDO_LIMIT) redoStack.removeLast();
        restore(undoStack.pop());
        clearEnvSel();                       /* 4.0 自动化批量：恢复快照后旧控制点引用失效，清空选择 */
        refreshTrackList();
        roll.repaint();
        posLabel.setText("已撤销（可再点 ↩ 继续回退，或 Ctrl+Y 重做）");
    }

    /** 重做：恢复撤销前的状态 */
    private void redo() {
        if (redoStack.isEmpty()) {
            JOptionPane.showMessageDialog(this, "没有可重做的操作", "编曲台", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        undoStack.push(snapshot());          /* 4.0 大5：直压撤销栈，不清重做栈（新操作才清） */
        while (undoStack.size() > UNDO_LIMIT) undoStack.removeLast();
        restore(redoStack.pop());
        clearEnvSel();                       /* 4.0 自动化批量：恢复快照后旧控制点引用失效，清空选择 */
        refreshTrackList();
        roll.repaint();
        posLabel.setText("已重做");
    }

    /* ==================== 编辑操作：复制 / 粘贴 / 剪切 / 删除 / 量化 ==================== */
    private void copyNotes() {
        if (selTrack == null) return;
        clipNotes = new ArrayList<>();
        for (Note n : selTrack.notes) clipNotes.add(new Note(n.start, n.dur, n.pitch));
        posLabel.setText("已复制「" + selTrack.name + "」" + clipNotes.size() + " 个音符（Ctrl+V 粘贴）");
    }
    private void pasteNotes() {
        if (selTrack == null || clipNotes.isEmpty()) {
            JOptionPane.showMessageDialog(this, "剪贴板为空（先 Ctrl+C 复制音符）", "编曲台", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        pushUndo();
        for (Note n : clipNotes) selTrack.notes.add(new Note(n.start, n.dur, n.pitch));
        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
        refreshTrackList();
        roll.repaint();
        posLabel.setText("已粘贴 " + clipNotes.size() + " 个音符到「" + selTrack.name + "」");
    }
    private void cutNotes() {
        copyNotes();
        deleteNotes();
    }
    private void deleteNotes() {
        if (selTrack == null || selTrack.notes.isEmpty()) return;
        pushUndo();
        selTrack.notes.clear();
        roll.selected = null;
        roll.hover = null;
        roll.repaint();
        posLabel.setText("已删除「" + selTrack.name + "」全部音符");
    }
    private void quantizeNotes() {
        if (selTrack == null || selTrack.notes.isEmpty()) return;
        pushUndo();
        int moved = 0;
        for (Note n : selTrack.notes) {
            double q = Math.round(n.start * snapDiv) / (double) snapDiv;   /* 4.0：按网格密度量化 */
            if (Math.abs(q - n.start) > 0.01) { n.start = Math.max(0, q); moved++; }
        }
        selTrack.notes.sort((a, b) -> Double.compare(a.start, b.start));
        roll.repaint();
        posLabel.setText("已量化 " + moved + " 个音符（按当前网格密度）");
    }

    /** 4.0 大5：音符力度批量调整（选中音符 ±10%；未选中则整轨） */
    private void adjustVelocity(double delta) {
        if (selTrack == null) return;
        pushUndo("vel");                   /* 4.0 大5：分组撤销——连续点力度±合并为一步 */
        Note sel = roll.selected;
        int n = 0;
        if (sel != null) {
            sel.vel = Math.max(0.1, Math.min(1.0, sel.vel + delta));
            n = 1;
        } else {
            for (Note x : selTrack.notes) { x.vel = Math.max(0.1, Math.min(1.0, x.vel + delta)); n++; }
        }
        roll.repaint();
        posLabel.setText("力度调整 " + n + " 个音符 " + (delta > 0 ? "+10%" : "-10%"));
    }

    /** 快照 → 重建工程 */
    private void restore(com.google.gson.JsonObject root) {
        stopPlay();
        bpm = root.has("bpm") ? root.get("bpm").getAsInt() : 120;
        if (bpmBox != null) bpmBox.setSelectedItem(String.valueOf(bpm));
        totalBeats = root.has("totalBeats") ? root.get("totalBeats").getAsInt() : 32;
        if (totalBeats < 8) totalBeats = 8;
        if (root.has("meta")) {   /* 4.0 大4：ere4.0 工程元数据（歌名/歌手/备注） */
            com.google.gson.JsonObject meta = root.getAsJsonObject("meta");
            projectName = meta.has("name") && !meta.get("name").getAsString().isEmpty() ? meta.get("name").getAsString() : "未命名工程";
            projectArtist = meta.has("artist") ? meta.get("artist").getAsString() : "";
            projectNote = meta.has("note") ? meta.get("note").getAsString() : "";
        } else {
            projectName = "未命名工程"; projectArtist = ""; projectNote = "";
        }
        tempoMap.clear();
        if (root.has("tempoMap")) {
            for (com.google.gson.JsonElement el : root.getAsJsonArray("tempoMap")) {
                com.google.gson.JsonArray pt = el.getAsJsonArray();
                tempoMap.add(new double[]{ pt.get(0).getAsDouble(), pt.get(1).getAsDouble() });
            }
            tempoMap.sort((a, c) -> Double.compare(a[0], c[0]));
        }
        if (root.has("layout")) {   /* .ere 布局配置：手动缩放宽度 + 循环区间 */
            com.google.gson.JsonObject ly = root.getAsJsonObject("layout");
            if (ly.has("cellW")) cellW = Math.max(24, Math.min(160, ly.get("cellW").getAsInt()));
            if (ly.has("loopA")) loopA = ly.get("loopA").getAsDouble();
            if (ly.has("loopB")) loopB = ly.get("loopB").getAsDouble();
        }
        tracks.clear();
        if (root.has("tracks")) {
            for (com.google.gson.JsonElement el : root.getAsJsonArray("tracks")) {
                com.google.gson.JsonObject o = el.getAsJsonObject();
                String name = o.has("name") ? o.get("name").getAsString() : "音轨";
                java.awt.Color color = new java.awt.Color(0x5C, 0xE0, 0xB0);
                if (o.has("color")) { try { color = java.awt.Color.decode(o.get("color").getAsString()); } catch (Exception ignored) {} }
                Track t = new Track(name, o.has("instrument") ? o.get("instrument").getAsInt() : 0, color);
                if (o.has("volume")) t.volume = o.get("volume").getAsDouble();
                if (o.has("solo")) t.solo = o.get("solo").getAsBoolean();
                if (o.has("mute")) t.mute = o.get("mute").getAsBoolean();
                if (o.has("pan")) t.pan = o.get("pan").getAsDouble();
                if (o.has("reverb")) t.reverb = o.get("reverb").getAsDouble();
                if (o.has("volEnv")) {
                    for (com.google.gson.JsonElement ee : o.getAsJsonArray("volEnv")) {
                        com.google.gson.JsonArray pa = ee.getAsJsonArray();
                        t.volEnv.add(new double[]{ pa.get(0).getAsDouble(), pa.get(1).getAsDouble() });
                    }
                }
                if (o.has("panEnv")) {   /* C1 声像自动化 */
                    for (com.google.gson.JsonElement ee : o.getAsJsonArray("panEnv")) {
                        com.google.gson.JsonArray pa = ee.getAsJsonArray();
                        t.panEnv.add(new double[]{ pa.get(0).getAsDouble(), pa.get(1).getAsDouble() });
                    }
                }
                if (o.has("audioFile")) {
                    t.audioFile = o.get("audioFile").getAsString();
                    t.audioStart = o.has("audioStart") ? o.get("audioStart").getAsDouble() : 0;
                    t.trimStart = o.has("trimStart") ? o.get("trimStart").getAsDouble() : 0;
                    t.trimEnd = o.has("trimEnd") ? o.get("trimEnd").getAsDouble() : -1;
                    t.fadeInS = o.has("fadeInS") ? o.get("fadeInS").getAsDouble() : 0;
                    t.fadeOutS = o.has("fadeOutS") ? o.get("fadeOutS").getAsDouble() : 0;
                    if (o.has("regions")) {   /* 4.0 波形专业版：区域编辑恢复（旧工程无此字段自动兼容） */
                        for (com.google.gson.JsonElement re : o.getAsJsonArray("regions")) {
                            com.google.gson.JsonObject rr = re.getAsJsonObject();
                            RegionEdit rg = new RegionEdit(rr.get("s").getAsDouble(), rr.get("e").getAsDouble());
                            rg.gain = rr.has("g") ? rr.get("g").getAsDouble() : 1.0;
                            rg.fadeIn = rr.has("fi") ? rr.get("fi").getAsDouble() : 0;
                            rg.fadeOut = rr.has("fo") ? rr.get("fo").getAsDouble() : 0;
                            t.regions.add(rg);
                        }
                    }
                }
                if (o.has("srcPath")) t.srcPath = o.get("srcPath").getAsString();
                if (o.has("sampleFile")) t.sampleFile = o.get("sampleFile").getAsString();
                if (o.has("slices")) {   /* 4.0 采样器2.0：切片恢复（旧工程无此字段自动兼容） */
                    t.slices = new ArrayList<>();
                    for (com.google.gson.JsonElement se : o.getAsJsonArray("slices")) {
                        com.google.gson.JsonObject ss = se.getAsJsonObject();
                        t.slices.add(new SampleSlice(ss.get("s").getAsDouble(), ss.get("e").getAsDouble(), ss.get("k").getAsInt()));
                    }
                }
                if (o.has("collapsed")) t.collapsed = o.get("collapsed").getAsBoolean();
                if (o.has("eqLow")) t.eqLow = o.get("eqLow").getAsDouble();
                if (o.has("eqHigh")) t.eqHigh = o.get("eqHigh").getAsDouble();
                if (o.has("delayMs")) t.delayMs = o.get("delayMs").getAsDouble();
                if (o.has("delayFb")) t.delayFb = o.get("delayFb").getAsDouble();
                if (o.has("sendReverb")) t.sendReverb = o.get("sendReverb").getAsDouble();   /* C5 效果总线发送量 */
                if (o.has("sendDelay")) t.sendDelay = o.get("sendDelay").getAsDouble();
                if (o.has("chordBlocks")) {
                    for (com.google.gson.JsonElement ce : o.getAsJsonArray("chordBlocks")) {
                        com.google.gson.JsonObject cc = ce.getAsJsonObject();
                        t.chordBlocks.add(new ChordBlock(cc.get("beat").getAsDouble(), cc.get("durBeats").getAsDouble(),
                                cc.get("name").getAsString(), cc.has("lowConf") && cc.get("lowConf").getAsBoolean()));
                    }
                }
                if (o.has("missing")) t.missing = o.get("missing").getAsBoolean();
                if (o.has("notes")) {
                    for (com.google.gson.JsonElement ne : o.getAsJsonArray("notes")) {
                        com.google.gson.JsonObject nn = ne.getAsJsonObject();
                        Note note = new Note(nn.get("s").getAsDouble(), nn.get("d").getAsDouble(), nn.get("p").getAsInt());
                        note.vel = nn.has("vel") ? nn.get("vel").getAsDouble() : 0.8;   /* 老工程默认力度 */
                        t.notes.add(note);
                    }
                }
                tracks.add(t);
            }
        }
        if (tracks.isEmpty()) tracks.add(new Track("音轨 1", 0, TRACK_COLORS[0]));
        for (Track t : tracks) if (t.audioFile != null) ensureWave(t);   /* D5 恢复波形缓存（工程打开/ere导入/undo） */
        selTrack = tracks.get(0);
        roll.setPreferredSize(new Dimension(KEY_W + (int) totalBeats * cellW + 24, KEYS * ROW_H + RULER_H + 16));
        roll.revalidate();
    }

    /** 保存工程：音轨/音符/音频轨/速度 → JSON（gson） */
    /** 原子写文本：先写 .tmp 再改名替换。
     *  工程文件直接 Files.write 一旦中途崩溃/断电就成了半截 JSON，工程再也打不开；
     *  改名是同一分区内的原子操作，最坏情况也只是丢掉这一次保存。 */
    static void writeAtomic(java.io.File f, String text) throws java.io.IOException {
        java.io.File tmp = new java.io.File(f.getAbsolutePath() + ".tmp");
        java.nio.file.Files.write(tmp.toPath(), text.getBytes("UTF-8"));
        try {
            java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            java.nio.file.Files.deleteIfExists(f.toPath());
            java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void saveProject() {
        stopPlay();
        /* 4.0 大4：ere3.0 旧工程 → 升级另存 ere4.0（不覆盖原工程） */
        if (openedVersion < 4.0) {
            int r = JOptionPane.showConfirmDialog(this,
                    "当前工程是 ere3.0 旧格式。保存时将升级为 ere4.0 新格式并另存为新文件（不覆盖原工程）。\n继续保存？",
                    "工程格式升级", JOptionPane.OK_CANCEL_OPTION);
            if (r != JOptionPane.OK_OPTION) return;
        }
        java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\composer_projects");
        dir.mkdirs();
        JFileChooser fc = new JFileChooser(dir);
        fc.setDialogTitle("保存编曲工程（ere4.0）");
        fc.setSelectedFile(new java.io.File((projectName == null || projectName.isEmpty() || "未命名工程".equals(projectName)
                ? "编曲工程_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm").format(new java.util.Date()) : projectName) + ".json"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.io.File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".json")) f = new java.io.File(f.getAbsolutePath() + ".json");
        try {
            String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(snapshot());
            writeAtomic(f, json);   /* 原子写：崩溃也不留半截工程 */
            openedVersion = 4.0;
            posLabel.setText("工程已保存（ere4.0）：" + f.getName());
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "保存失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** 4.0 小4：工程元数据面板（歌名/歌手/BPM/备注，随工程保存） */
    private void showMetaDialog() {
        JPanel p = new JPanel(new java.awt.GridLayout(4, 2, 8, 6));
        p.setBackground(BG2);
        JTextField nm = new JTextField(projectName == null ? "" : projectName);
        JTextField ar = new JTextField(projectArtist == null ? "" : projectArtist);
        JTextField bm = new JTextField(String.valueOf(bpm));
        JTextField nt = new JTextField(projectNote == null ? "" : projectNote);
        p.add(metaLabel("歌名：")); p.add(nm);
        p.add(metaLabel("歌手：")); p.add(ar);
        p.add(metaLabel("BPM：")); p.add(bm);
        p.add(metaLabel("备注：")); p.add(nt);
        int r = JOptionPane.showConfirmDialog(this, p, "工程元数据", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION) return;
        projectName = nm.getText().trim().isEmpty() ? "未命名工程" : nm.getText().trim();
        projectArtist = ar.getText().trim();
        projectNote = nt.getText().trim();
        try {
            int b = Integer.parseInt(bm.getText().trim());
            if (b >= 40 && b <= 240) { bpm = b; if (bpmBox != null) bpmBox.setSelectedItem(String.valueOf(bpm)); }
        } catch (Exception ignore) { }
        posLabel.setText("元数据已更新：「" + projectName + "」" + (projectArtist.isEmpty() ? "" : " / " + projectArtist));
    }

    private JLabel metaLabel(String s) {
        JLabel l = new JLabel(s);
        l.setForeground(TEXT);
        l.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        return l;
    }

    /** 4.0 引擎小3：工程完整性校验工具（素材缺失 / 轨道异常自动检测，不阻断打开） */
    private void checkProjectIntegrity() {
        java.util.List<String> issues = new ArrayList<>();
        for (Track t : tracks) {
            if (t.audioFile != null) {
                java.io.File af = new java.io.File(t.audioFile);
                if (!af.exists()) issues.add("音频素材缺失：「" + t.name + "」→ " + t.audioFile);
            }
            if (t.sampleFile != null) {
                java.io.File sf = new java.io.File(t.sampleFile);
                if (!sf.exists()) issues.add("采样素材缺失：「" + t.name + "」→ " + t.sampleFile);
            }
            if (t.volume < 0.0 || t.volume > 2.0) issues.add("轨道音量异常：「" + t.name + "」volume=" + t.volume);
            for (Note n : t.notes) {
                if (n.pitch < 21 || n.pitch > 108) { issues.add("音高越界：「" + t.name + "」MIDI=" + n.pitch); break; }
                if (n.start < 0.0 || n.dur <= 0.0) { issues.add("音符参数异常：「" + t.name + "」start=" + n.start + " dur=" + n.dur); break; }
            }
        }
        if (issues.isEmpty()) {
            posLabel.setText("完整性校验通过：" + tracks.size() + " 条音轨无异常");
            return;
        }
        StringBuilder sb = new StringBuilder("检测到 " + issues.size() + " 项问题：\n\n");
        for (String s : issues) sb.append("• ").append(s).append("\n");
        sb.append("\n缺失素材不影响打开，重新添加后保存即可。");
        JOptionPane.showMessageDialog(this, sb.toString(), "工程完整性校验", JOptionPane.WARNING_MESSAGE);
    }

    /** 打开工程：从 JSON 重建全部音轨/音符/音频轨（兼容 ere3.0 旧工程） */
    public void openProject() {
        stopPlay();
        JFileChooser fc = new JFileChooser(new java.io.File(System.getProperty("user.dir") + "\\composer_projects"));
        fc.setDialogTitle("打开编曲工程");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("编曲工程 (*.json)", "json"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        openProjectFile(fc.getSelectedFile());
    }

    /** 4.0 全局小1：启动页「最近工程」直接打开指定工程文件（跳过文件选择器） */
    public void openProjectFile(java.io.File f) {
        if (f == null || !f.exists()) return;
        stopPlay();
        try {
            String json = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            com.google.gson.JsonObject root = new com.google.gson.JsonParser().parse(json).getAsJsonObject();
            /* 4.0 大4：版本检测——ere3.0 旧工程兼容打开，保存时升级另存 */
            openedVersion = (root.has("version") && root.get("version").getAsString().startsWith("4")) ? 4.0 : 3.0;
            pushUndo();          /* 打开前也留一个撤销点 */
            restore(root);
            refreshTrackList();
            roll.repaint();
            checkProjectIntegrity();   /* 4.0 引擎小3：素材缺失/轨道异常自动检测 */
            if (openedVersion < 4.0) {
                JOptionPane.showMessageDialog(this, "已兼容打开 ere3.0 旧工程。\n保存时将升级为 ere4.0 新格式并另存（不覆盖原工程）。", "工程格式", JOptionPane.INFORMATION_MESSAGE);
                posLabel.setText("已打开 ere3.0 旧工程（保存时升级 ere4.0）：" + f.getName());
            } else {
                posLabel.setText("工程已打开（ere4.0）：" + f.getName() + "（" + tracks.size() + " 条音轨）");
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "打开失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void renderMetronome(float[][] buf, double spb) {
        int sr = SR;
        for (int beat = 0; beat < totalBeats; beat++) {
            int start = (int) beatToSample(beat);
            int len = (int) (0.045 * sr);
            if (start + len >= buf[0].length) break;
            boolean acc = beat % 4 == 0;
            double f = acc ? 2093 : 1046;
            for (int i = 0; i < len; i++) {
                double t = i / (double) sr;
                double env = Math.exp(-t * 70.0);
                double val = Math.sin(2 * Math.PI * f * t) * env * (acc ? 0.32 : 0.2);
                buf[0][start + i] += val;
                buf[1][start + i] += val;
            }
        }
    }

    /** 采样缓存：路径 → mono float[]（归一化，基准音 A4=440Hz） */
    private final java.util.Map<String, float[]> sampleCache = new java.util.HashMap<>();
    private final java.util.Map<String, Float> sampleRates = new java.util.HashMap<>();   /* 4.0 采样器2.0：路径 → 采样率（切片时长换算） */

    private float[] loadSample(String path) {
        float[] s = sampleCache.get(path);
        if (s != null) return s;
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return null;
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(f);
            javax.sound.sampled.AudioFormat srcFmt = ais.getFormat();
            sampleRates.put(path, srcFmt.getSampleRate());
            javax.sound.sampled.AudioFormat mono = new javax.sound.sampled.AudioFormat(srcFmt.getSampleRate(), 16, 1, true, false);
            javax.sound.sampled.AudioInputStream conv = AudioSystem.getAudioInputStream(mono, ais);
            java.io.ByteArrayOutputStream bout = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = conv.read(tmp, 0, tmp.length)) > 0) bout.write(tmp, 0, n);
            conv.close();
            byte[] data = bout.toByteArray();
            int cnt = data.length / 2;
            float[] out = new float[cnt];
            float max = 0;
            for (int i = 0; i < cnt; i++) {
                out[i] = (short) ((data[i * 2] & 0xFF) | ((data[i * 2 + 1] & 0xFF) << 8)) / 32768f;
                max = Math.max(max, Math.abs(out[i]));
            }
            if (max > 0) for (int i = 0; i < cnt; i++) out[i] /= max;
            sampleCache.put(path, out);
            return out;
        } catch (Exception e) { return null; }
    }

    /** 4.0 采样器2.0：切片轨渲染——音符按琴键 key 触发对应切片，原速播放（不变速，保持鼓音色） */
    private void renderSampleSlice(float[][] buf, int start, int len, int key, double ampL, double ampR, Track t) {
        float[] s = loadSample(t.sampleFile);
        if (s == null || len <= 0) return;
        SampleSlice sl = null;
        if (t.slices != null) for (SampleSlice x : t.slices) if (x.key == key) { sl = x; break; }
        if (sl == null) return;
        Float srF = sampleRates.get(t.sampleFile);
        float sr = srF == null ? 44100f : srF;
        int i0 = (int) (sl.start * sr), i1 = (int) (sl.end * sr);
        if (i1 > s.length) i1 = s.length;
        if (i0 >= i1) return;
        for (int i = 0; i < len && i0 + i < i1; i++) {
            buf[0][start + i] += s[i0 + i] * ampL;
            buf[1][start + i] += s[i0 + i] * ampR;
        }
    }

    /** 4.0 采样器2.0：瞬态检测——短时能量突增定位鼓点/节奏 onset，返回秒列表 */
    private List<Double> detectOnsets(float[] s, float sr) {
        List<Double> ons = new ArrayList<>();
        if (s == null || s.length < sr * 0.05f) return ons;
        int win = (int) sr / 60;                 /* ~16ms 窗口 */
        int hop = win / 2;
        float[] en = new float[(s.length - win) / hop + 1];
        float maxEn = 0;
        for (int i = 0; i < en.length; i++) {
            int base = i * hop;
            float e = 0;
            for (int j = 0; j < win; j++) { float v = s[base + j]; e += v * v; }
            en[i] = e;
            if (e > maxEn) maxEn = e;
        }
        float thrAbs = maxEn * 0.12f;            /* 绝对底噪（全局峰值的12%） */
        for (int i = 2; i < en.length - 1; i++) {
            float prev = Math.max(en[i - 1], en[i - 2]);
            if (en[i] > prev * 1.6f && en[i] > thrAbs && en[i] >= en[i + 1]) {
                double sec = i * hop / (double) sr;
                if (sec >= 0.02) {               /* 丢弃文件头 20ms 内的误触发 */
                    if (!ons.isEmpty() && sec - ons.get(ons.size() - 1) < 0.06) ons.set(ons.size() - 1, sec);
                    else ons.add(sec);
                }
            }
        }
        return ons;
    }

    /** 4.0 采样器2.0：把采样轨切成切片轨——按瞬态（鼓点）切分，key 从 36（C1）起逐个分配 */
    private void sliceTrackByOnsets(Track t) {
        if (t == null || t.sampleFile == null) return;
        float[] s = loadSample(t.sampleFile);
        Float srF = sampleRates.get(t.sampleFile);
        float sr = srF == null ? 44100f : srF;
        if (s == null || s.length < sr * 0.05f) return;
        List<Double> ons = detectOnsets(s, sr);
        List<SampleSlice> slices = new ArrayList<>();
        int key = 36;
        for (int i = 0; i < ons.size() && key <= 96; i++) {
            double s0 = ons.get(i);
            double s1 = (i + 1 < ons.size()) ? ons.get(i + 1) : s.length / (double) sr;
            if (s1 - s0 < 0.015) continue;       /* 过短片段跳过 */
            slices.add(new SampleSlice(s0, s1, key++));
        }
        if (slices.size() < 2) {
            JOptionPane.showMessageDialog(this, "这段音频没有检测到足够的鼓点/瞬态（仅 " + ons.size() + " 个），\n可改用「节拍网格切分」按 BPM 等分。", "采样器 2.0", JOptionPane.WARNING_MESSAGE);
            return;
        }
        pushUndo();
        t.slices = slices;
        t.name = "鼓片 " + new java.io.File(t.sampleFile).getName().replaceFirst("\\.(?i)wav$", "") + " ×" + slices.size();
        refreshTrackList();
        roll.repaint();
        posLabel.setText("鼓点切片完成：「" + t.name + "」 共 " + slices.size() + " 片（琴键 " + keyRangeText(slices) + "），画音符/键盘按键打节奏");
    }

    /** 4.0 采样器2.0：把采样轨切成切片轨——按工程 BPM 网格等分（beatLen=每片拍数：0.25/0.5/1），key 从 36 起 */
    private void sliceTrackByGrid(Track t, double beatLen) {
        if (t == null || t.sampleFile == null) return;
        float[] s = loadSample(t.sampleFile);
        Float srF = sampleRates.get(t.sampleFile);
        float sr = srF == null ? 44100f : srF;
        if (s == null) return;
        double durS = s.length / (double) sr;
        double sliceS = beatLen * 60.0 / bpm;
        int cnt = (int) Math.ceil(durS / sliceS);
        if (cnt > 32) cnt = 32;
        if (cnt < 2) { JOptionPane.showMessageDialog(this, "采样太短，无法按当前 BPM 网格切分", "采样器 2.0", JOptionPane.WARNING_MESSAGE); return; }
        List<SampleSlice> slices = new ArrayList<>();
        for (int i = 0, key = 36; i < cnt && key <= 96; i++, key++) {
            double s0 = i * sliceS, s1 = Math.min(durS, (i + 1) * sliceS);
            if (s1 - s0 < 0.015) continue;
            slices.add(new SampleSlice(s0, s1, key));
        }
        pushUndo();
        t.slices = slices;
        t.name = "节拍片 " + new java.io.File(t.sampleFile).getName().replaceFirst("\\.(?i)wav$", "") + " ×" + slices.size();
        refreshTrackList();
        roll.repaint();
        posLabel.setText("网格切分完成：「" + t.name + "」 共 " + slices.size() + " 片（每片 " + String.format("%.2f", sliceS) + " 秒，琴键 " + keyRangeText(slices) + "）");
    }

    private String keyRangeText(List<SampleSlice> slices) {
        if (slices.isEmpty()) return "";
        int lo = slices.get(0).key, hi = slices.get(0).key;
        for (SampleSlice x : slices) { lo = Math.min(lo, x.key); hi = Math.max(hi, x.key); }
        return lo + "-" + hi;
    }

    /** 4.0 采样器2.0：切片映射编辑——批量移调 / 删除选中 / 重置映射 / 试听切片 */
    private void openSliceMapDialog(final Track t) {
        if (t == null || t.slices == null || t.slices.isEmpty()) return;
        final JDialog dlg = new JDialog(SwingUtilities.getWindowAncestor(this), "切片映射编辑 · " + t.name, Dialog.ModalityType.MODELESS);
        dlg.setSize(520, 400);
        dlg.setLocationRelativeTo(SwingUtilities.getWindowAncestor(this));
        dlg.setBackground(BG2);
        final javax.swing.DefaultListModel<SampleSlice> m = new javax.swing.DefaultListModel<>();
        for (SampleSlice x : t.slices) m.addElement(x);
        final javax.swing.JList<SampleSlice> list = new javax.swing.JList<>(m);
        list.setBackground(BG0);
        list.setForeground(new Color(0xE6, 0xEC, 0xF2));
        list.setBorder(BorderFactory.createLineBorder(BG3));
        list.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        list.setSelectionMode(javax.swing.ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        list.setCellRenderer(new javax.swing.DefaultListCellRenderer() {
            @Override public java.awt.Component getListCellRendererComponent(javax.swing.JList<?> l, Object v, int i, boolean s, boolean f) {
                SampleSlice x = (SampleSlice) v;
                return super.getListCellRendererComponent(l, String.format("琴键 %d · %.2f ~ %.2f s（长 %.2f s）", x.key, x.start, x.end, x.end - x.start), i, s, f);
            }
        });
        final javax.sound.sampled.Clip[] pClip = new javax.sound.sampled.Clip[1];
        final JLabel info = new JLabel("共 " + t.slices.size() + " 片 · 选中后可用下方按钮批量编辑，试听原速播放切片");
        info.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        info.setForeground(SUB);

        final Runnable playSel = () -> {
            SampleSlice x = list.getSelectedValue();
            if (x == null) return;
            if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; }
            try {
                float[] s = loadSample(t.sampleFile);
                Float srF = sampleRates.get(t.sampleFile);
                float sr = srF == null ? 44100f : srF;
                if (s == null) return;
                int i0 = (int) (x.start * sr), i1 = (int) Math.min(s.length, x.end * sr);
                int n = Math.max(0, i1 - i0);
                byte[] out = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    short v = (short) Math.max(-32768, Math.min(32767, s[i0 + i] * 32767));
                    out[i * 2] = (byte) (v & 0xFF); out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
                }
                javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(sr, 16, 1, true, false);
                javax.sound.sampled.Clip clip = javax.sound.sampled.AudioSystem.getClip();
                clip.open(fmt, out, 0, out.length);
                pClip[0] = clip;
                clip.start();
            } catch (Exception ex) { info.setText("试听失败：" + ex.getMessage()); }
        };
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBackground(BG2);
        root.setBorder(new EmptyBorder(12, 14, 10, 14));
        root.add(new JScrollPane(list), BorderLayout.CENTER);
        JPanel ctl = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
        ctl.setOpaque(false);
        JButton bUp = new JButton("整体移调 +12");
        darkButton(bUp);
        bUp.setToolTipText("所有切片琴键 +12（高一个八度）");
        JButton bDn = new JButton("整体移调 −12");
        darkButton(bDn);
        bDn.setToolTipText("所有切片琴键 −12（低一个八度）");
        JButton bDel = new JButton("删除选中切片");
        darkButton(bDel);
        JButton bReset = new JButton("重置映射");
        darkButton(bReset);
        bReset.setToolTipText("琴键从 36 起重排，恢复顺序触发");
        JButton bPlay = new JButton("试听选中");
        darkButton(bPlay);
        JButton bClose = new JButton("关闭");
        darkButton(bClose);
        ctl.add(bPlay); ctl.add(bUp); ctl.add(bDn); ctl.add(bDel); ctl.add(bReset); ctl.add(bClose);
        root.add(ctl, BorderLayout.SOUTH);
        root.add(info, BorderLayout.NORTH);

        bUp.addActionListener(e -> { pushUndo(); for (SampleSlice x : t.slices) if (x.key + 12 <= 96) x.key += 12; list.repaint(); info.setText("已整体移调 +12（高八度），共 " + t.slices.size() + " 片"); });
        bDn.addActionListener(e -> { pushUndo(); for (SampleSlice x : t.slices) if (x.key - 12 >= 21) x.key -= 12; list.repaint(); info.setText("已整体移调 −12（低八度），共 " + t.slices.size() + " 片"); });
        bDel.addActionListener(e -> {
            java.util.List<SampleSlice> sel = list.getSelectedValuesList();
            if (sel.isEmpty()) return;
            pushUndo();
            for (SampleSlice x : sel) t.slices.remove(x);
            m.clear(); for (SampleSlice x : t.slices) m.addElement(x);
            info.setText("已删除 " + sel.size() + " 片，剩余 " + t.slices.size() + " 片");
        });
        bReset.addActionListener(e -> {
            pushUndo();
            int k = 36;
            for (SampleSlice x : t.slices) x.key = k++;
            list.repaint();
            info.setText("已重置映射：琴键从 36 起顺序分配");
        });
        bPlay.addActionListener(e -> playSel.run());
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) playSel.run(); }
        });
        bClose.addActionListener(e -> { if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; } dlg.dispose(); });
        dlg.setContentPane(root);
        dlg.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowClosed(java.awt.event.WindowEvent e) { if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; } }
        });
        dlg.setVisible(true);
    }

    /** 采样音色渲染：按目标频率变速播放（线性插值重采样） */
    private void renderSample(float[][] buf, int start, int len, double freq, double ampL, double ampR, Track t) {
        float[] s = loadSample(t.sampleFile);
        if (s == null || len <= 0) return;
        double ratio = freq / 440.0;
        for (int i = 0; i < len; i++) {
            double pos = i * ratio;
            int i0 = (int) pos;
            if (i0 >= s.length - 1) break;
            double frac = pos - i0;
            double v = s[i0] * (1 - frac) + s[i0 + 1] * frac;
            buf[0][start + i] += (float) (v * ampL);
            buf[1][start + i] += (float) (v * ampR);
        }
    }

    private void normalize(float[][] buf) {        float peak = 0.0001f;
        for (int ch = 0; ch < 2; ch++)
            for (int i = 0; i < buf[ch].length; i++) {
                float a = Math.abs(buf[ch][i]);
                if (a > peak) peak = a;
            }
        if (peak > 0.95f) {
            float k = 0.92f / peak;
            for (int ch = 0; ch < 2; ch++)
                for (int i = 0; i < buf[ch].length; i++) buf[ch][i] *= k;
        }
    }

    /* ==================== 播放 ==================== */
    private boolean loopPlay = false;   /* 循环播放（区间：loopA..loopB，默认整曲） */
    private double loopA = 0, loopB = 32;   /* 3.0 循环区间（拍），标尺金色条显示 */

    private void startPlay() {
        if (playing) return;
        stopFlag = false;
        final float[][] buf = renderAll();
        playThread = new Thread(() -> {
            try {
                AudioFormat fmt = new AudioFormat(SR, 16, 2, true, false);
                line = AudioSystem.getSourceDataLine(fmt);
                line.open(fmt, 8192);
                line.start();
                byte[] out = new byte[8192];
                int idx = (int) beatToSample(playPos);   /* 从当前定位处开播（点击时间线跳转后生效） */
                long t0 = System.nanoTime();
                int loopStartS = (int) beatToSample(loopA);
                int loopEndS = (int) beatToSample(Math.min(loopB, totalBeats));
                while (!stopFlag) {
                    if (idx >= buf[0].length || (loopPlay && idx >= loopEndS)) {
                        if (loopPlay) { idx = loopStartS; continue; }   /* 循环播放：按区间 loopA..loopB 回头 */
                        break;
                    }
                    int avail = line.available();
                    if (avail <= 0) { Thread.sleep(2); continue; }
                    int n = Math.min(out.length / 4, avail / 4);
                    n = Math.min(n, buf[0].length - idx);
                    if (n <= 0) break;
                    for (int i = 0; i < n; i++) {
                        double gl = buf[0][idx + i] * masterGain;
                        double gr = buf[1][idx + i] * masterGain;
                        short l = (short) (Math.max(-1, Math.min(1, gl)) * 32767);
                        short r = (short) (Math.max(-1, Math.min(1, gr)) * 32767);
                        out[i * 4] = (byte) (l & 0xFF); out[i * 4 + 1] = (byte) ((l >> 8) & 0xFF);
                        out[i * 4 + 2] = (byte) (r & 0xFF); out[i * 4 + 3] = (byte) ((r >> 8) & 0xFF);
                    }
                    line.write(out, 0, n * 4);
                    idx += n;
                    double pos = sampleToBeat(idx);
                    playPos = pos;
                    SwingUtilities.invokeLater(() -> {
                        posLabel.setText(String.format("位置 %.1f / %d 拍%s", pos, (int) totalBeats, loopPlay ? "（循环中）" : ""));
                        if (transportTime != null) {
                            double sec = pos * 60.0 / bpm;
                            int mm = (int) (sec / 60), ss = (int) (sec % 60), ff = (int) ((sec - (int) sec) * 100);
                            transportTime.setText(String.format("%02d:%02d.%02d · %d/%d 拍", mm, ss, ff, (int) pos, (int) totalBeats));
                        }
                        roll.repaint();
                        /* 播放跟随：播放线靠近视口右缘时，卷帘自动向右滑 */
                        if (rollViewport != null) {
                            Rectangle vr = rollViewport.getViewRect();
                            int px = KEY_W + (int) (pos * cellW);
                            if (px > vr.x + vr.width - 220 || px < vr.x + 40) {
                                rollViewport.setViewPosition(new Point(Math.max(0, px - 320), vr.y));
                            }
                        }
                    });
                }
                line.drain();
                line.close();
                line = null;
            } catch (Exception ex) {
                ex.printStackTrace();
            } finally {
                playing = false;
                playPos = 0;
                SwingUtilities.invokeLater(() -> { playBtn.setSelected(false); roll.repaint(); });
            }
        });
        playing = true;
        playThread.setDaemon(true);
        playThread.start();
    }

    public void stopPlay() {
        stopFlag = true;
        if (line != null) { try { line.stop(); line.close(); } catch (Exception ignored) {} line = null; }
        playing = false;
        playPos = 0;
        playBtn.setSelected(false);
        if (transportTime != null) transportTime.setText("00:00.00 · 0/" + (int) totalBeats + " 拍");
        if (rollViewport != null) rollViewport.setViewPosition(new Point(0, 0));   /* 卷帘滑回开头 */
        roll.repaint();
    }

    /** 点击时间线跳转：未播放则定位，播放中则从新位置续播 */
    private void seekTo(double beat) {
        double b = Math.max(0, Math.min(totalBeats - 0.5, beat));
        boolean wasPlaying = playing;
        if (wasPlaying) stopPlay();
        playPos = b;
        if (wasPlaying) startPlay();
        else roll.repaint();
        posLabel.setText("定位到 " + String.format("%.1f", b) + " 拍" + (wasPlaying ? "，已续播" : ""));
        if (transportTime != null) {
            double sec = b * 60.0 / bpm;
            int mm = (int) (sec / 60), ss = (int) (sec % 60), ff = (int) ((sec - (int) sec) * 100);
            transportTime.setText(String.format("%02d:%02d.%02d · %d/%d 拍", mm, ss, ff, (int) b, (int) totalBeats));
        }
    }

    /* ==================== 导出 WAV ==================== */
    private void exportWav() {
        stopPlay();
        float[][] buf = renderAll();
        JFileChooser fc = new JFileChooser(new File(System.getProperty("user.dir"), "remix"));
        fc.setDialogTitle("导出编曲为 WAV（44.1kHz 立体声）");
        fc.setSelectedFile(new File("我的编曲.wav"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".wav")) f = new File(f.getAbsolutePath() + ".wav");
        try {
            writeWav(f, buf);
            JOptionPane.showMessageDialog(this, "已导出：" + f.getAbsolutePath(), "导出成功", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "导出失败：" + ex.getMessage(), "导出失败", JOptionPane.ERROR_MESSAGE);
        }
    }

    /* ==================== D3 一键母带（v3.7）：多段压缩 + -14LUFS + 硬限幅，内存处理不改原始素材 ==================== */

    private void openMasteringDialog() {
        stopPlay();
        /* 空工程检查 */
        boolean anyContent = false;
        for (Track t : tracks) {
            if (t != null && (!t.notes.isEmpty() || t.audioFile != null || t.sampleFile != null)) { anyContent = true; break; }
        }
        if (!anyContent) {
            JOptionPane.showMessageDialog(this, "工程还没有任何内容：请先添加音符、音频或采样，再进行母带处理。",
                    "空工程", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        java.awt.Window owner = javax.swing.SwingUtilities.getWindowAncestor(this);
        final JDialog dlg = new JDialog(owner, "一键母带", Dialog.ModalityType.MODELESS);
        dlg.setSize(480, 330);
        dlg.setLocationRelativeTo(owner);
        dlg.setBackground(BG2);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(BG2);
        root.setBorder(new EmptyBorder(18, 20, 16, 20));

        /* 标题 + 链路说明 */
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JLabel title = new JLabel("一键母带");
        title.setFont(new Font("Microsoft YaHei", Font.BOLD, 17));
        title.setForeground(TEXT);
        head.add(title, BorderLayout.WEST);
        JLabel safe = new JLabel("内存运算 · 不改原始素材");
        safe.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        safe.setForeground(new Color(0x3C, 0xC9, 0x8A));
        head.add(safe, BorderLayout.EAST);
        root.add(head, BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);

        JLabel chain = new JLabel("<html>处理链路：<b>简易多段压缩</b>（低频/中频/高频分频独立压缩） → "
                + "<b>-14 LUFS</b> 响度标准化 → <b>硬限幅</b> 防削波（峰值 ≤ -0.5 dBFS）</html>");
        chain.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        chain.setForeground(SUB);
        chain.setBorder(new EmptyBorder(4, 0, 10, 0));
        body.add(chain);

        /* 压缩强度 */
        JPanel opt = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        opt.setOpaque(false);
        JLabel oLab = new JLabel("压缩强度：");
        oLab.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        oLab.setForeground(TEXT);
        opt.add(oLab);
        final JComboBox<String> strBox = new JComboBox<>(new String[]{"标准", "轻柔", "强力"});
        strBox.setPreferredSize(new Dimension(80, 24));
        strBox.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        darkCombo(strBox);
        strBox.setToolTipText("标准：2.8:1 压缩，兼顾响度与动态；轻柔：1.8:1 更自然；强力：4:1 更响更实");
        opt.add(strBox);
        body.add(opt);
        body.add(Box.createVerticalStrut(6));

        /* 状态（进度提示） */
        final JLabel status = new JLabel("就绪：点「片段预览」或「导出成品」开始处理");
        status.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        status.setForeground(SUB);
        status.setBorder(new EmptyBorder(4, 0, 4, 0));
        body.add(status);

        /* 预览区：试听原始 / 试听母带（取工程中部 10 秒片段对比） */
        JPanel pv = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        pv.setOpaque(false);
        JButton preRaw = new JButton("试听原始");
        darkButton(preRaw);
        preRaw.setToolTipText("播放工程中段 10 秒未处理混音（母带前效果）");
        JButton preMast = new JButton("试听母带");
        darkButton(preMast);
        preMast.setToolTipText("播放同一片段经母带处理后的效果（多段压缩 + 响度标准化 + 限幅）");
        pv.add(preRaw); pv.add(preMast);
        body.add(pv);
        body.add(Box.createVerticalStrut(10));

        /* 底部按钮 */
        JPanel foot = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        foot.setOpaque(false);
        JButton export = new JButton("导出成品 WAV");
        darkButton(export);
        export.setToolTipText("整曲母带处理后导出成品 WAV（44.1kHz 立体声），原始素材与 ere 工程完全不变");
        JButton close = new JButton("关闭");
        darkButton(close);
        foot.add(export); foot.add(close);
        body.add(foot);

        root.add(body, BorderLayout.CENTER);
        dlg.setContentPane(root);

        final javax.sound.sampled.Clip[] pClip = new javax.sound.sampled.Clip[1];
        final float[][][] rawHolder = new float[1][][];
        final float[][][] mastHolder = new float[1][][];
        final int[] previewStart = { 0 };

        /* 后台一次性渲染 + 母带处理，进度提示 */
        final Runnable proc = new Runnable() {
            public void run() {
                status.setText("正在渲染混音并处理（多段压缩 → 响度标准化 → 限幅）…");
                status.setForeground(new Color(0xEF, 0xAF, 0x4D));
                export.setEnabled(false); preRaw.setEnabled(false); preMast.setEnabled(false);
                new SwingWorker<float[][], Void>() {
                    @Override protected float[][] doInBackground() {
                        float[][] raw = renderAll();
                        /* 静音工程检查 */
                        double peak = 0;
                        for (int c = 0; c < 2; c++) for (int i = 0; i < raw[c].length; i++) {
                            double v = Math.abs(raw[c][i]); if (v > peak) peak = v;
                        }
                        if (peak < 0.0001) { pair = null; return raw; }
                        float[][] mast = processMastering(raw, strBox.getSelectedIndex());
                        pair = new float[][][]{ raw, mast };
                        return raw;
                    }
                    @Override protected void done() {
                        try {
                            get();
                            float[][][] r = pair;
                            if (r == null) {
                                status.setText("工程听起来是静音：请先添加音符、音频或采样，再试一次。");
                                status.setForeground(new Color(0xF0, 0x6A, 0x6A));
                            } else {
                                rawHolder[0] = r[0]; mastHolder[0] = r[1];
                                int half = rawHolder[0][0].length / 2;
                                previewStart[0] = Math.max(0, half - SR * 5);
                                int maxStart = rawHolder[0][0].length - SR * 10;
                                if (previewStart[0] > maxStart) previewStart[0] = Math.max(0, maxStart);
                                status.setText("处理完成：响度已标准化到 -14 LUFS，峰值限幅 -0.5 dBFS。可试听对比或导出。");
                                status.setForeground(new Color(0x3C, 0xC9, 0x8A));
                            }
                        } catch (Exception ex) {
                            status.setText("处理失败：" + ex.getMessage());
                            status.setForeground(new Color(0xF0, 0x6A, 0x6A));
                        } finally {
                            export.setEnabled(true); preRaw.setEnabled(true); preMast.setEnabled(true);
                        }
                    }
                }.execute();
            }
        };

        /* 试听播放（复用独立 Clip） */
        final Runnable playBuf = new Runnable() {
            public void run() { }
        };

        preRaw.addActionListener(e -> playMasteringClip(rawHolder[0], previewStart[0], pClip));
        preMast.addActionListener(e -> playMasteringClip(mastHolder[0], previewStart[0], pClip));
        export.addActionListener(e -> {
            stopPlay();
            if (mastHolder[0] == null) { proc.run(); return; }   /* 未处理先处理 */
            JFileChooser fc = new JFileChooser(new File(System.getProperty("user.dir"), "remix"));
            fc.setDialogTitle("导出母带成品 WAV（44.1kHz 立体声，-14 LUFS）");
            fc.setSelectedFile(new File("母带成品.wav"));
            if (fc.showSaveDialog(dlg) != JFileChooser.APPROVE_OPTION) return;
            File f = fc.getSelectedFile();
            if (!f.getName().toLowerCase().endsWith(".wav")) f = new File(f.getAbsolutePath() + ".wav");
            try {
                writeWav(f, mastHolder[0]);
                status.setText("已导出：" + f.getName() + "（原始素材与 ere 工程未做任何改动）");
                status.setForeground(new Color(0x3C, 0xC9, 0x8A));
            } catch (Exception ex) {
                status.setText("导出失败：" + ex.getMessage());
                status.setForeground(new Color(0xF0, 0x6A, 0x6A));
            }
        });
        close.addActionListener(e -> {
            if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; }
            dlg.dispose();
        });
        dlg.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowClosed(java.awt.event.WindowEvent e) {
                if (pClip[0] != null) { try { pClip[0].stop(); pClip[0].close(); } catch (Exception ignored) {} pClip[0] = null; }
            }
        });
        /* 打开即后台预备：渲染 + 处理一次，预览/导出直接可用 */
        SwingUtilities.invokeLater(proc);
        dlg.setVisible(true);
    }

    private float[][][] pair;   /* 母带处理结果 {raw, mast}（SwingWorker 后台写入，done 提取） */

    /** 播放母带对比片段（10 秒，独立 Clip，与主播放不冲突） */
    private void playMasteringClip(float[][] buf, int startS, javax.sound.sampled.Clip[] holder) {
        if (buf == null || buf.length < 2 || buf[0] == null) return;
        if (holder[0] != null) { try { holder[0].stop(); holder[0].close(); } catch (Exception ignored) {} holder[0] = null; }
        try {
            int len = Math.min(SR * 10, buf[0].length - Math.max(0, startS));
            if (len <= 0) return;
            byte[] data = new byte[len * 4];
            for (int i = 0; i < len; i++) {
                short l = (short) (Math.max(-1, Math.min(1, buf[0][startS + i])) * 32767);
                short r = (short) (Math.max(-1, Math.min(1, buf[1][startS + i])) * 32767);
                data[i * 4] = (byte) (l & 0xFF); data[i * 4 + 1] = (byte) ((l >> 8) & 0xFF);
                data[i * 4 + 2] = (byte) (r & 0xFF); data[i * 4 + 3] = (byte) ((r >> 8) & 0xFF);
            }
            javax.sound.sampled.AudioFormat fmt = new javax.sound.sampled.AudioFormat(SR, 16, 2, true, false);
            javax.sound.sampled.Clip clip = javax.sound.sampled.AudioSystem.getClip();
            clip.open(fmt, data, 0, data.length);
            holder[0] = clip;
            clip.addLineListener(e -> {
                if (e.getType() == javax.sound.sampled.LineEvent.Type.STOP) { try { clip.close(); } catch (Exception ignored) {} }
            });
            clip.start();
        } catch (Exception ignored) {}
    }

    /** 母带处理链路：三频段压缩 → -14 LUFS 响度标准化（简化 K 权重校准）→ 硬限幅 -0.5 dBFS。全程内存计算 */
    private float[][] processMastering(float[][] in, int strength) {
        int n = in[0].length;
        int sr = SR;
        double ratio;
        double thrDb;
        if (strength <= 0) { ratio = 2.8; thrDb = -18; }
        else if (strength == 1) { ratio = 1.8; thrDb = -20; }
        else { ratio = 4.0; thrDb = -16; }
        float[][] out = new float[2][n];
        /* 三频段压缩：one-pole 分频（低频 <150Hz / 中频 150-4000 / 高频 >4k）+ 各段独立包络压缩 */
        double aLow = 2.0 * Math.PI * 150.0 / sr;
        double aHi  = 2.0 * Math.PI * 4000.0 / sr;
        double aAtt = 1.0 - Math.exp(-1.0 / (sr * 0.005));   /* 5ms 起音 */
        double aRel = 1.0 - Math.exp(-1.0 / (sr * 0.120));   /* 120ms 释放 */
        for (int c = 0; c < 2; c++) {
            double[] lp150 = new double[n], lp4k = new double[n];
            double sLow = 0, sHi = 0;
            for (int i = 0; i < n; i++) {
                sLow += aLow * (in[c][i] - sLow);
                lp150[i] = sLow;
                sHi += aHi * (in[c][i] - sHi);
                lp4k[i] = sHi;
            }
            double[] lo = new double[n], mid = new double[n], hi = new double[n];
            for (int i = 0; i < n; i++) {
                lo[i] = lp150[i];
                hi[i] = in[c][i] - lp4k[i];
                mid[i] = in[c][i] - lo[i] - hi[i];
            }
            double[][] bands = { lo, mid, hi };
            for (double[] b : bands) {
                double env = 0;
                for (int i = 0; i < n; i++) {
                    double abs = Math.abs(b[i]);
                    double a = abs > env ? aAtt : aRel;
                    env += a * (abs - env);
                    double envDb = 20.0 * Math.log10(Math.max(1e-6, env));
                    if (envDb > thrDb) {
                        double gr = (thrDb + (envDb - thrDb) / ratio) - envDb;
                        b[i] *= Math.pow(10.0, gr / 20.0);
                    }
                }
            }
            for (int i = 0; i < n; i++) out[c][i] = (float) (lo[i] + mid[i] + hi[i]);
        }
        /* -14 LUFS 响度标准化（简化校准：全频 RMS + 0.8dB 修正近似感知响度） */
        double rms = 0;
        for (int c = 0; c < 2; c++) for (int i = 0; i < n; i++) rms += (double) out[c][i] * out[c][i];
        rms = Math.sqrt(rms / (2.0 * n));
        double rmsDb = 20.0 * Math.log10(Math.max(1e-9, rms));
        double gainDb = (-14.0) - rmsDb + 0.8;
        double g = Math.pow(10.0, gainDb / 20.0);
        /* 硬限幅 -0.5 dBFS 防削波 */
        double lim = Math.pow(10.0, -0.5 / 20.0);
        for (int c = 0; c < 2; c++) {
            for (int i = 0; i < n; i++) {
                double v = out[c][i] * g;
                out[c][i] = (float) (v > lim ? lim : (v < -lim ? -lim : v));
            }
        }
        return out;
    }

    /* ==================== 导出 MIDI（可到 FL Studio / MuseScore 继续编） ==================== */
    /** 圆形小图标（轨道色点用，避免 ● 字形在部分字体下渲染成方块） */
    private static javax.swing.ImageIcon circleIcon(Color c, int d) {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(d, d, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(c);
        g.fillOval(0, 0, d - 1, d - 1);
        g.dispose();
        return new javax.swing.ImageIcon(img);
    }

    /* ==================== .ere 工程包导入/导出（比赛存档与提交） ==================== */
    /** 顶部菜单栏【工程】：导出/导入 .ere 工程包 + 原有 JSON 工程 + MIDI 出口 */
    private JMenuBar buildProjectMenu() {
        JMenuBar mb = new JMenuBar();
        mb.setOpaque(true);
        mb.setBackground(BG2);
        mb.setBorder(javax.swing.BorderFactory.createLineBorder(LINE));
        JMenu m = new JMenu("工程");
        m.setForeground(TEXT);
        m.setBackground(BG2);
        JMenuItem exp = new JMenuItem("导出工程包（.ere）");
        exportMenuItem = exp;   /* 3.0 收尾：置灰控制（空工程禁用） */
        exp.setToolTipText("把整个工程打包成 .ere 压缩包（project.json + 每轨 MIDI + 音频素材可选），比赛存档/提交用");
        exp.addActionListener(e -> exportProject());
        JMenuItem imp = new JMenuItem("导入工程包（.ere）");
        imp.setToolTipText("解压 .ere 包，完整复原轨道/音符/音频/BPM/布局到编曲台");
        imp.addActionListener(e -> importProject());
        m.add(exp); m.add(imp);
        m.addSeparator();
        JMenuItem saveJ = new JMenuItem("保存工程（JSON）");
        saveJ.addActionListener(e -> saveProject());
        JMenuItem openJ = new JMenuItem("打开工程（JSON）");
        openJ.addActionListener(e -> openProject());
        m.add(saveJ); m.add(openJ);
        m.addSeparator();
        JMenuItem midiJ = new JMenuItem("导出 MIDI");
        midiJ.addActionListener(e -> exportMidi());
        m.add(midiJ);
        m.addSeparator();
        /* 4.0 全局大4：自动快照间隔（后台定时保存当前工程，崩溃恢复用） */
        JMenu snapMenu = new JMenu("自动快照间隔");
        snapMenu.setForeground(TEXT);
        for (final int sec : new int[]{30, 60, 120, 0}) {
            String lab = sec == 0 ? "关闭" : "每 " + sec + " 秒";
            JMenuItem it = new JMenuItem((AUTO_SAVE_SEC == sec ? "✓ " : "") + lab);
            it.addActionListener(e -> {
                AUTO_SAVE_SEC = sec;
                startAutoSave();
                showStatus("自动快照：" + (sec == 0 ? "已关闭" : "每 " + sec + " 秒后台保存一次（崩溃可恢复）"), 0);
            });
            snapMenu.add(it);
        }
        m.add(snapMenu);
        mb.add(m);
        return mb;
    }

    /* ---- 4.0 全局大4：后台增量快照（定时快照 + 崩溃恢复） ---- */
    public void startAutoSave() {
        if (autoSaveTimer != null) { autoSaveTimer.stop(); autoSaveTimer = null; }
        if (AUTO_SAVE_SEC <= 0) return;
        autoSaveTimer = new javax.swing.Timer(AUTO_SAVE_SEC * 1000, e -> doAutoSave());
        autoSaveTimer.start();
    }
    private void doAutoSave() {
        try {
            java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\composer_projects\\_autosave");
            dir.mkdirs();
            java.io.File f = new java.io.File(dir, "snapshot_autosave.json");   /* 保留最近一份，防磁盘膨胀 */
            String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(snapshot());
            writeAtomic(f, json);   /* 原子写：崩溃也不留半截工程 */
        } catch (Exception ignored) {}
    }
    /** 崩溃恢复检测：打开编曲台时调用；存在快照 → 询问是否恢复 */
    public void checkAutoSaveRecover() {
        final java.io.File f = new java.io.File(System.getProperty("user.dir") + "\\composer_projects\\_autosave\\snapshot_autosave.json");
        if (!f.exists()) return;
        javax.swing.SwingUtilities.invokeLater(() -> {
            int r = JOptionPane.showConfirmDialog(this,
                    "检测到上次未保存的工程快照（自动保存时间：" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(f.lastModified())) + "）。\n是否恢复该快照？",
                    "崩溃快照恢复", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (r == JOptionPane.YES_OPTION) openProjectFile(f);
        });
    }

    /** 导出工程包：zip 内 project.json + midi/track_N.mid（每轨）+ audio/（可选音频素材）；素材缺失收集提示 */
    private void exportProject() {
        stopPlay();
        JFileChooser fc = new JFileChooser(lastExportDir);   /* 3.0 收尾：记住上次导出目录 */
        fc.setDialogTitle("导出工程包（.ere，比赛存档/提交用）");
        fc.setSelectedFile(new File("工程包_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm").format(new java.util.Date()) + ".ere"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".ere")) f = new File(f.getAbsolutePath() + ".ere");
        int withAudio = JOptionPane.showConfirmDialog(this,
                "是否打包音频素材？（原始音频 + 拉伸缓存 + 采样 WAV）\n比赛提交推荐【是】：包体完整，换电脑导入也能完全复原。\n\n【否】只含 MIDI 音符 + 工程参数，音频轨按本地路径引用，换电脑会缺失。",
                "导出工程包", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        boolean packAudio = (withAudio == JOptionPane.YES_OPTION);
        java.util.List<String> missing = new java.util.ArrayList<>();
        try {
            java.io.File dir = new java.io.File(System.getProperty("user.dir") + "\\composer_projects");
            dir.mkdirs();
            /* 填 .ere 包内资源映射 → snapshot() 会写进 project.json */
            for (int i = 0; i < tracks.size(); i++) {
                Track t = tracks.get(i);
                t.audioBundle = null; t.srcBundle = null; t.sampleBundle = null;
                if (packAudio) {
                    if (t.audioFile != null) t.audioBundle = "audio/track_" + i + ".wav";
                    if (t.srcPath != null) {
                        File sp = new File(t.srcPath);
                        if (sp.exists()) t.srcBundle = "audio/src_" + i + "_" + sp.getName();
                    }
                    if (t.sampleFile != null) t.sampleBundle = "audio/sample_" + i + ".wav";
                }
            }
            com.google.gson.JsonObject root = snapshot();
            byte[] jsonBytes = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root).getBytes("UTF-8");
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(f))) {
                zos.setLevel(6);
                putEntry(zos, "project.json", jsonBytes);
                byte[] preview = capturePreview();   /* 3.0 工程包预览缩略图：截图失败返回 null，不影响导出 */
                if (preview != null) putEntry(zos, "preview.png", preview);
                int midiIdx = 0;
                for (Track t : tracks) {   /* 每轨一个 MIDI（音符轨，音频轨跳过） */
                    if (t.audioFile != null || t.notes.isEmpty()) continue;
                    File tmp = java.io.File.createTempFile("ere_midi_", ".mid");
                    try { writeTrackMidi(tmp, bpm, t); putEntry(zos, "midi/track_" + (++midiIdx) + ".mid", java.nio.file.Files.readAllBytes(tmp.toPath())); }
                    catch (Exception ex) { missing.add("MIDI 轨「" + t.name + "」：" + ex.getMessage()); }
                    finally { tmp.delete(); }
                }
                if (packAudio) {
                    for (int i = 0; i < tracks.size(); i++) {
                        Track t = tracks.get(i);
                        copyToZip(zos, t.audioBundle, t.audioFile, missing);
                        copyToZip(zos, t.srcBundle, t.srcPath, missing);
                        copyToZip(zos, t.sampleBundle, t.sampleFile, missing);
                    }
                }
            }
            for (Track t : tracks) { t.audioBundle = null; t.srcBundle = null; t.sampleBundle = null; }
            if (!missing.isEmpty()) {
                JOptionPane.showMessageDialog(this, "以下素材缺失，已跳过打包（工程参数完整保留）：\n" + String.join("\n", missing),
                        "导出完成 · 部分素材缺失", JOptionPane.WARNING_MESSAGE);
            }
            posLabel.setText("工程包已导出：" + f.getName() + (packAudio ? "（含音频素材）" : "（不含音频素材）") + "，共 " + tracks.size() + " 条音轨");
            lastExportDir = fc.getCurrentDirectory();   /* 3.0 收尾：记忆上次导出目录 */
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "导出工程包失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** zip 写一个条目（bytes） */
    private void putEntry(java.util.zip.ZipOutputStream zos, String name, byte[] data) throws java.io.IOException {
        zos.putNextEntry(new java.util.zip.ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    /** 捕获编曲台当前可视区域 → PNG bytes（工程包预览图）；窗口未显示/最小化/异常 → null，截图失败不中断导出 */
    private byte[] capturePreview() {
        try {
            java.awt.Window win = javax.swing.SwingUtilities.getWindowAncestor(this);
            if (win == null || !win.isShowing()) return null;   /* 最小化/不可见跳过（避免黑屏/空白图） */
            java.awt.Dimension sz = win.getSize();
            if (sz.width < 100 || sz.height < 100) return null;
            repaint();   /* 先 repaint，避免截到空白画布 */
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(sz.width, sz.height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = img.createGraphics();
            g.setColor(BG0);
            g.fillRect(0, 0, sz.width, sz.height);
            win.printAll(g);   /* printAll 完整渲染（含滚动区），不依赖前台/屏幕 */
            g.dispose();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", bos);
            return bos.toByteArray();
        } catch (Exception ex) {
            return null;
        }
    }

    /** 独立截图：捕获编曲台画面另存 PNG 到本地（工具栏【截图】，不打包进 .ere） */
    private void saveScreenshot() {
        byte[] png = capturePreview();
        if (png == null) {
            JOptionPane.showMessageDialog(this, "截图失败：编曲台窗口不可见（可能被最小化）或捕获异常。", "编曲台", JOptionPane.WARNING_MESSAGE);
            return;
        }
        JFileChooser fc = new JFileChooser(lastShotDir);   /* 3.0 收尾：记住上次截图目录 */
        fc.setDialogTitle("保存编曲台截图（PNG）");
        fc.setSelectedFile(new File("编曲截图_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm").format(new java.util.Date()) + ".png"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".png")) f = new File(f.getAbsolutePath() + ".png");
        try {
            java.nio.file.Files.write(f.toPath(), png);
            posLabel.setText("截图已保存：" + f.getName());
            lastShotDir = fc.getCurrentDirectory();   /* 3.0 收尾：记忆上次截图目录 */
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "截图保存失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** 把源文件复制进 zip（文件不存在则记缺失，跳过） */
    private void copyToZip(java.util.zip.ZipOutputStream zos, String bundle, String srcPath, java.util.List<String> missing) {
        if (bundle == null || srcPath == null) return;
        File src = new File(srcPath);
        if (!src.exists()) { missing.add("「" + src.getName() + "」"); return; }
        try (java.io.InputStream in = new java.io.FileInputStream(src)) {
            zos.putNextEntry(new java.util.zip.ZipEntry(bundle));
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
            zos.closeEntry();
        } catch (Exception ex) { missing.add("「" + src.getName() + "」：" + ex.getMessage()); }
    }

    /** 导入工程包：解压 → 版本校验 → 路径改写（包内资源优先）→ restore 复原，缺失素材弹窗标记 */
    private void importProject() {
        stopPlay();
        JFileChooser fc = new JFileChooser(lastImportDir);   /* 3.0 收尾：记住上次导入目录 */
        fc.setDialogTitle("导入工程包（.ere）");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("聆境工程包 (*.ere)", "ere"));
        /* 3.0 缩略预览：选中 .ere 时读包内 preview.png 渲染小图；无图/损坏显示占位，不阻塞导入 */
        JLabel previewLab = new JLabel("未选择 .ere 工程包", SwingConstants.CENTER);
        previewLab.setPreferredSize(new java.awt.Dimension(380, 230));
        previewLab.setOpaque(true);
        previewLab.setBackground(BG3);   /* 3.0 收尾：更深占位底，深色界面统一 */
        previewLab.setForeground(SUB);
        previewLab.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));   /* 加粗居中，占位更醒目 */
        previewLab.setBorder(javax.swing.BorderFactory.createLineBorder(LINE));
        fc.setAccessory(previewLab);
        fc.addPropertyChangeListener(JFileChooser.SELECTED_FILE_CHANGED_PROPERTY, ev -> {
            File sel = fc.getSelectedFile();
            previewLab.setIcon(null);
            if (sel == null || !sel.getName().toLowerCase().endsWith(".ere")) { previewLab.setText("未选择 .ere 工程包"); return; }
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(sel)) {
                java.util.zip.ZipEntry pe = zf.getEntry("preview.png");
                if (pe == null) { previewLab.setText("无工程预览"); return; }
                java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(zf.getInputStream(pe));
                if (img == null) { previewLab.setText("无工程预览（图片损坏）"); return; }
                int w = img.getWidth(), h = img.getHeight();
                double k = Math.min(340.0 / w, 200.0 / h);
                if (k > 1) k = 1;
                int tw = Math.max(1, (int) (w * k)), th = Math.max(1, (int) (h * k));
                previewLab.setIcon(new javax.swing.ImageIcon(img.getScaledInstance(tw, th, java.awt.Image.SCALE_SMOOTH)));
                previewLab.setText(null);
            } catch (Exception ex) {
                previewLab.setText("无工程预览");
            }
        });
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File ere = fc.getSelectedFile();
        lastImportDir = fc.getCurrentDirectory();   /* 3.0 收尾：记忆上次导入目录 */
        java.util.List<String> missing = new java.util.ArrayList<>();
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(ere)) {
            java.util.zip.ZipEntry je = zf.getEntry("project.json");
            if (je == null) {
                JOptionPane.showMessageDialog(this, "这不是有效的聆境工程包（缺少 project.json）。", "导入工程包", JOptionPane.ERROR_MESSAGE);
                return;
            }
            String json = new String(readEntry(zf, je), "UTF-8");
            com.google.gson.JsonObject root = new com.google.gson.JsonParser().parse(json).getAsJsonObject();
            int ver = root.has("ereVersion") ? root.get("ereVersion").getAsInt() : 0;
            if (ver > 1) {
                int go = JOptionPane.showConfirmDialog(this,
                        "该工程包版本较新（ereVersion=" + ver + "，当前支持 1）。\n继续导入可能丢失新版本特性，是否继续？",
                        "导入工程包 · 版本兼容", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (go != JOptionPane.YES_OPTION) return;
            }
            /* 解压到 composer_projects/ere_import/<工程名>/，同名自动加序号 */
            String baseName = ere.getName().replaceAll("(?i)\\.ere$", "");
            File outDir = new File(System.getProperty("user.dir") + "\\composer_projects\\ere_import\\" + baseName);
            int n = 1;
            while (outDir.exists()) { outDir = new File(outDir.getParent(), baseName + "(" + (n++) + ")"); }
            outDir.mkdirs();
            java.util.Enumeration<? extends java.util.zip.ZipEntry> es = zf.entries();
            while (es.hasMoreElements()) {
                java.util.zip.ZipEntry e = es.nextElement();
                if (e.isDirectory()) continue;
                File target = new File(outDir, e.getName().replace('/', java.io.File.separatorChar));
                target.getParentFile().mkdirs();
                java.nio.file.Files.write(target.toPath(), readEntry(zf, e));
            }
            /* 路径改写：包内资源 → 解压后本地路径；缺失 → missing 标记 */
            if (root.has("tracks")) {
                for (com.google.gson.JsonElement el : root.getAsJsonArray("tracks")) {
                    com.google.gson.JsonObject o = el.getAsJsonObject();
                    if (o.has("audioBundle")) {
                        File pf = new File(outDir, o.get("audioBundle").getAsString().replace('/', java.io.File.separatorChar));
                        if (pf.exists()) o.addProperty("audioFile", pf.getAbsolutePath());
                        else { o.addProperty("missing", true); missing.add("「" + (o.has("name") ? o.get("name").getAsString() : "音轨") + "」音频缺失，该轨播放将静音"); }
                        o.remove("audioBundle");
                    }
                    if (o.has("srcBundle")) {
                        File pf = new File(outDir, o.get("srcBundle").getAsString().replace('/', java.io.File.separatorChar));
                        if (pf.exists()) o.addProperty("srcPath", pf.getAbsolutePath());
                        o.remove("srcBundle");
                    }
                    if (o.has("sampleBundle")) {
                        File pf = new File(outDir, o.get("sampleBundle").getAsString().replace('/', java.io.File.separatorChar));
                        if (pf.exists()) o.addProperty("sampleFile", pf.getAbsolutePath());
                        else { o.addProperty("missing", true); missing.add("「" + (o.has("name") ? o.get("name").getAsString() : "音轨") + "」采样缺失，该轨将静音"); }
                        o.remove("sampleBundle");
                    }
                    if (o.has("audioFile") && !new File(o.get("audioFile").getAsString()).exists()) {
                        o.addProperty("missing", true);
                        missing.add("「" + (o.has("name") ? o.get("name").getAsString() : "音轨") + "」音频缺失（本地路径不存在），该轨播放将静音");
                    }
                    if (o.has("sampleFile") && !new File(o.get("sampleFile").getAsString()).exists()) {
                        o.addProperty("missing", true);
                        missing.add("「" + (o.has("name") ? o.get("name").getAsString() : "音轨") + "」采样缺失（本地路径不存在），该轨将静音");
                    }
                }
            }
            pushUndo();
            restore(root);
            refreshTrackList();
            roll.repaint();
            if (!missing.isEmpty()) {
                JOptionPane.showMessageDialog(this, "工程已导入，但以下素材在包内缺失（对应音轨已标记，播放将静音）：\n" + String.join("\n", missing),
                        "导入完成 · 部分素材缺失", JOptionPane.WARNING_MESSAGE);
            }
            posLabel.setText("工程包已导入：" + ere.getName() + "（" + tracks.size() + " 条音轨，" + bpm + " BPM）");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "导入工程包失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** 从 ZipFile 读一个条目全部字节 */
    private byte[] readEntry(java.util.zip.ZipFile zf, java.util.zip.ZipEntry e) throws java.io.IOException {
        try (java.io.InputStream in = zf.getInputStream(e)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    /** 单轨写 MIDI（.ere 包内每轨一个；含 tempo 事件，480 PPQ，鼓走第 10 通道） */
    private void writeTrackMidi(File f, int bpm, Track t) throws Exception {
        javax.sound.midi.Sequence seq = new javax.sound.midi.Sequence(javax.sound.midi.Sequence.PPQ, 480);
        javax.sound.midi.Track mt = seq.createTrack();
        int uspq = 60000000 / bpm;
        javax.sound.midi.MetaMessage tempo = new javax.sound.midi.MetaMessage();
        byte[] tb = { (byte) (uspq >> 16), (byte) ((uspq >> 8) & 0xFF), (byte) (uspq & 0xFF) };
        tempo.setMessage(0x51, tb, 3);
        mt.add(new javax.sound.midi.MidiEvent(tempo, 0));
        int chan = (t.instrument == 7) ? 9 : 0;
        for (Note n : t.notes) {
            long onTick = (long) (n.start * 480);
            long offTick = (long) ((n.start + n.dur) * 480);
            mt.add(new javax.sound.midi.MidiEvent(new javax.sound.midi.ShortMessage(javax.sound.midi.ShortMessage.NOTE_ON, chan, n.pitch, Math.max(20, Math.min(127, (int) (n.vel * 127)))), onTick));
            mt.add(new javax.sound.midi.MidiEvent(new javax.sound.midi.ShortMessage(javax.sound.midi.ShortMessage.NOTE_OFF, chan, n.pitch, 0), offTick));
        }
        javax.sound.midi.MidiSystem.write(seq, 1, f);
    }

    private void exportMidi() {
        stopPlay();
        JFileChooser fc = new JFileChooser(new File(System.getProperty("user.dir") + "\\composer_projects"));
        fc.setDialogTitle("导出 MIDI（到 FL Studio / Cubase / MuseScore 打开继续编）");
        fc.setSelectedFile(new File("编曲_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm").format(new java.util.Date()) + ".mid"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        String low = f.getName().toLowerCase();
        if (!low.endsWith(".mid") && !low.endsWith(".midi")) f = new File(f.getAbsolutePath() + ".mid");
        try {
            javax.sound.midi.Sequence seq = new javax.sound.midi.Sequence(javax.sound.midi.Sequence.PPQ, 480);
            javax.sound.midi.Track mt = seq.createTrack();
            int uspq = 60000000 / bpm;
            javax.sound.midi.MetaMessage tempo = new javax.sound.midi.MetaMessage();
            byte[] tb = { (byte) (uspq >> 16), (byte) ((uspq >> 8) & 0xFF), (byte) (uspq & 0xFF) };
            tempo.setMessage(0x51, tb, 3);
            mt.add(new javax.sound.midi.MidiEvent(tempo, 0));
            int ch = 0;
            for (Track t : tracks) {
                if (t.audioFile != null || t.notes.isEmpty()) continue;
                int chan = (t.instrument == 7) ? 9 : (ch++ % 16);   /* 鼓走 GM 第 10 轨 */
                for (Note n : t.notes) {
                    long onTick = (long) (n.start * 480);
                    long offTick = (long) ((n.start + n.dur) * 480);
                    mt.add(new javax.sound.midi.MidiEvent(new javax.sound.midi.ShortMessage(javax.sound.midi.ShortMessage.NOTE_ON, chan, n.pitch, 100), onTick));
                    mt.add(new javax.sound.midi.MidiEvent(new javax.sound.midi.ShortMessage(javax.sound.midi.ShortMessage.NOTE_OFF, chan, n.pitch, 0), offTick));
                }
            }
            javax.sound.midi.MidiSystem.write(seq, 1, f);
            posLabel.setText("MIDI 已导出：" + f.getName() + "（共 " + ch + " 个音符轨）");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "MIDI 导出失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
        }
    }

    /* ==================== 分轨导出（每轨单独 WAV，像真 DAW 一样进混音台） ==================== */
    /** 只渲染一条轨（含音频轨），返回归一化立体声缓冲 */
    private float[][] renderTrack(Track only) {
        int total = (int) beatToSample(totalBeats) + SR + 1;
        float[][] buf = new float[2][total];
        if (only.mute) return buf;
        if (only.audioFile != null) {
            mixAudioTrack(buf, only);
        } else if (only.instrument == 17 && only.sampleFile != null) {
            if (only.slices != null) {   /* 4.0 采样器2.0：切片轨——按琴键原速触发切片 */
                for (Note n : only.notes) {
                    double pa = panAt(only, n.start);
                    double ang = ((pa == -9.0 ? only.pan : pa) + 1.0) / 2.0 * (Math.PI / 2.0);
                    int start = (int) beatToSample(n.start);
                    int len = (int) (beatToSample(n.start + n.dur) - beatToSample(n.start));
                    if (start >= total) continue;
                    double amp = only.volume * 0.9 * n.vel * envAt(only, n.start);
                    renderSampleSlice(buf, start, Math.min(len, total - start), n.pitch, amp * Math.cos(ang), amp * Math.sin(ang), only);
                }
            } else {   /* 普通采样音色：按音符音高变速播放真实 WAV 采样 */
                for (Note n : only.notes) {
                    double pa = panAt(only, n.start);
                    double ang = ((pa == -9.0 ? only.pan : pa) + 1.0) / 2.0 * (Math.PI / 2.0);
                    int start = (int) beatToSample(n.start);
                    int len = (int) (beatToSample(n.start + n.dur) - beatToSample(n.start));
                    if (start >= total) continue;
                    double freq = 440.0 * Math.pow(2, (n.pitch - 69) / 12.0);
                    double amp = only.volume * 0.9 * n.vel * envAt(only, n.start);
                    renderSample(buf, start, Math.min(len, total - start), freq, amp * Math.cos(ang), amp * Math.sin(ang), only);
                }
            }
        } else {
            Voice v = VOICES[only.instrument];
            for (Note n : only.notes) {
                double pa = panAt(only, n.start);
                double ang = ((pa == -9.0 ? only.pan : pa) + 1.0) / 2.0 * (Math.PI / 2.0);
                int start = (int) beatToSample(n.start);
                int len = (int) (beatToSample(n.start + n.dur) - beatToSample(n.start));
                if (start >= total) continue;
                double freq = (only.instrument == 7) ? 0 : 440.0 * Math.pow(2, (n.pitch - 69) / 12.0);
                double amp = only.volume * 0.42 * n.vel * envAt(only, n.start);
                double ampL = amp * Math.cos(ang);
                double ampR = amp * Math.sin(ang);
                renderNote(buf, start, Math.min(len, total - start), freq, ampL, ampR, only.reverb, v, only.instrument == 7, n.pitch);
            }
        }
        double peak = 0;
        for (int c = 0; c < 2; c++) for (float s : buf[c]) peak = Math.max(peak, Math.abs(s));
        if (peak > 0.95 && peak > 0) {
            double k = 0.95 / peak;
            for (int c = 0; c < 2; c++) for (int i = 0; i < buf[c].length; i++) buf[c][i] *= (float) k;
        }
        applyFx(buf, only);
        return buf;
    }

    /** 每轨插入式效果器：EQ 低/高频增益（一阶滤波）+ 延迟回声（导出/播放均生效） */
    private void applyFx(float[][] buf, Track t) {
        int len = buf[0].length;
        double lowG = Math.pow(10, t.eqLow / 20.0);
        double highG = Math.pow(10, t.eqHigh / 20.0);
        if (Math.abs(lowG - 1.0) > 0.005 || Math.abs(highG - 1.0) > 0.005) {
            double a = 0.14;
            for (int c = 0; c < 2; c++) {
                double prev = 0;
                for (int i = 0; i < len; i++) {
                    double x = buf[c][i];
                    double low = prev + a * (x - prev);
                    prev = low;
                    double high = x - low;
                    buf[c][i] = (float) (low * lowG + high * highG);
                }
            }
        }
        if (t.delayMs > 1 && t.delayFb > 0.001) {
            int d = (int) (t.delayMs / 1000.0 * SR);
            if (d < len) {
                double fb = Math.min(0.6, t.delayFb);
                float[][] orig = new float[2][len];
                for (int c = 0; c < 2; c++) System.arraycopy(buf[c], 0, orig[c], 0, len);
                for (int c = 0; c < 2; c++) {
                    for (int i = d; i < len; i++) {
                        buf[c][i] = (float) (buf[c][i] + orig[c][i - d] * fb);
                    }
                }
            }
        }
    }

    private void exportStems() {
        stopPlay();
        JFileChooser fc = new JFileChooser(new File(System.getProperty("user.dir") + "\\composer_projects"));
        fc.setDialogTitle("选择分轨导出目录（每条音轨一个独立 WAV）");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File dir = fc.getSelectedFile();
        int ok = 0;
        for (Track t : tracks) {
            try {
                float[][] buf = renderTrack(t);
                String safe = t.name.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
                writeWav(new File(dir, safe + ".wav"), buf);
                ok++;
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this, "分轨「" + t.name + "」导出失败：" + ex.getMessage(), "编曲台", JOptionPane.ERROR_MESSAGE);
            }
        }
        posLabel.setText("分轨导出完成：" + ok + " 条轨 → " + dir.getName());
    }

    private void writeWav(File f, float[][] buf) throws Exception {
        int total = buf[0].length;
        int dataLen = total * 4;
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(f)))) {
            dos.writeBytes("RIFF");
            dos.writeInt(Integer.reverseBytes(36 + dataLen));
            dos.writeBytes("WAVE");
            dos.writeBytes("fmt ");
            dos.writeInt(Integer.reverseBytes(16));
            dos.writeShort(Short.reverseBytes((short) 1));
            dos.writeShort(Short.reverseBytes((short) 2));
            dos.writeInt(Integer.reverseBytes(SR));
            dos.writeInt(Integer.reverseBytes(SR * 4));
            dos.writeShort(Short.reverseBytes((short) 4));
            dos.writeShort(Short.reverseBytes((short) 16));
            dos.writeBytes("data");
            dos.writeInt(Integer.reverseBytes(dataLen));
            byte[] chunk = new byte[8192];
            int idx = 0;
            while (idx < total) {
                int n = Math.min(2048, total - idx);
                for (int i = 0; i < n; i++) {
                    short l = (short) (Math.max(-1, Math.min(1, buf[0][idx + i])) * 32767);
                    short r = (short) (Math.max(-1, Math.min(1, buf[1][idx + i])) * 32767);
                    chunk[i * 4] = (byte) (l & 0xFF); chunk[i * 4 + 1] = (byte) ((l >> 8) & 0xFF);
                    chunk[i * 4 + 2] = (byte) (r & 0xFF); chunk[i * 4 + 3] = (byte) ((r >> 8) & 0xFF);
                }
                dos.write(chunk, 0, n * 4);
                idx += n;
            }
        }
    }
}
