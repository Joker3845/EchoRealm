package audio.player;

import java.awt.Color;
import java.awt.Font;

/* 全局设计系统（从 MusicPlayerApp 抽出来，供主类和各个自绘控件共用）。
 * 统一在这里改色，免得颜色散落各处。
 *
 * 2026-10-11 按 QQ 音乐风格重调主色：QQ 绿主色 + 浅绿选中态，白底干净清爽。
 * 2026-10-12 支持深色模式：颜色常量为可变，setDark(true/false) 整板切换。
 * 2026-10-14 2.0 皮肤系统：4 套主题（聆境绿/夜空蓝/极光青/曜石红），每套含深浅两板主色。
 * 2026-10-15 3.0 设计系统 Token 化：新增字号 5 级 / 间距 4px 栅格 / 圆角 / 语义色
 *          （C_BORDER/C_HOVER/C_PRESSED/C_DANGER/C_WARN）+ 字体常量；
 *          新增第 5 套主题「专业深灰」（索引 4，3.0 默认）：专业 DAW 深灰蓝底，
 *          默认 themeIndex 改为 4，旧 4 套主题 API 完全兼容。 */
public final class Theme {
    private Theme() {}

    public static boolean dark = false;
    /** 当前主题索引（0=聆境绿 1=夜空蓝 2=极光青 3=曜石红 4=专业深灰） */
    public static int themeIndex = 4;
    public static final String[] THEME_NAMES = {"聆境绿", "夜空蓝", "极光青", "曜石红", "专业深灰"};

    /* 每套主题 8 个主色：lightAccent/lightAccent2/lightSelect/lightLrc/darkAccent/darkAccent2/darkSelect/darkLrc */
    private static final int[][] ACCENTS = {
            {0x31C27C, 0x1FA66B, 0xD9F2E6, 0x31C27C, 0x35D08E, 0x2AB77A, 0x1F3A2E, 0x3EE09C},  /* 聆境绿（QQ 绿，默认） */
            {0x5B7CFA, 0x4A66D9, 0xE4E9FD, 0x5B7CFA, 0x7C96FF, 0x6682EC, 0x232A4A, 0x8FA6FF},  /* 夜空蓝（音乐 APP 经典蓝紫） */
            {0x22C7A9, 0x17A98F, 0xD9F5EE, 0x22C7A9, 0x2AD9B8, 0x1FC0A2, 0x1E3A33, 0x35E6C5},  /* 极光青（青绿渐变感） */
            {0xE2554B, 0xC8433A, 0xFBE3E1, 0xE2554B, 0xF0685E, 0xE0564C, 0x3A2422, 0xFF7A70},  /* 曜石红（暖色） */
            {0x2E9E6B, 0x1F8A59, 0xD9F2E6, 0x2E9E6B, 0x3FD08C, 0x2AB77A, 0x1F3A2E, 0x3EE09C}   /* 专业深灰（3.0 默认，深灰蓝底 + 聆境绿） */
    };

    /* ==================== 3.0 设计系统 Token ==================== */

    /* 字体 */
    public static final String FONT_UI   = "Microsoft YaHei UI";
    public static final String FONT_MONO = "Consolas";   /* 数字 / 时间码等宽 */

    /* 字号 5 级 */
    public static final int F_TITLE   = 20;   /* 面板大标题 */
    public static final int F_HEAD    = 15;   /* 小节标题 / 导航项 */
    public static final int F_BODY    = 13;   /* 正文 / 表格 */
    public static final int F_NUM     = 12;   /* 数字 / 时间码 */
    public static final int F_CAPTION = 11;   /* 说明 / 角标 */

    /* 间距栅格（4px 基） */
    public static final int SP_1 = 4,  SP_2 = 8,  SP_3 = 12;
    public static final int SP_4 = 16, SP_5 = 20, SP_6 = 24, SP_8 = 32;

    /* 圆角 4 级（V4.0：统一圆角设计语言） */
    public static final int RADIUS_XS = 4, RADIUS_SM = 8, RADIUS_MD = 12, RADIUS_LG = 16;

    /* ==================== 语义色（随深浅整板切换） ==================== */

    public static Color C_BG       = new Color(0xF5, 0xF7, 0xF6);
    public static Color C_PANEL    = new Color(0xFF, 0xFF, 0xFF);
    public static Color C_PANEL2   = new Color(0xF0, 0xF4, 0xF2);
    public static Color C_BORDER   = new Color(0xE2, 0xE6, 0xEC);   /* 分隔线 / 描边 */
    public static Color C_TEXT     = new Color(0x1F, 0x23, 0x29);
    public static Color C_SUB      = new Color(0x8A, 0x92, 0xA3);
    public static Color C_ACCENT   = new Color(0x31, 0xC2, 0x7C);   /* 主题主色 */
    public static Color C_ACCENT2  = new Color(0x1F, 0xA6, 0x6B);   /* 深主色（hover/渐变） */
    public static Color C_SELECT   = new Color(0xD9, 0xF2, 0xE6);   /* 主色选中态 */
    public static Color C_HOVER    = new Color(0xEC, 0xF2, 0xF9);   /* 悬停底 */
    public static Color C_PRESSED  = new Color(0xE1, 0xEA, 0xF4);   /* 按下底 */
    public static Color C_DANGER   = new Color(0xE5, 0x5B, 0x5B);   /* 危险 / 删除 */
    public static Color C_WARN     = new Color(0xE8, 0xA3, 0x3C);   /* 警告 / 待办 */
    public static Color C_LRC_ACT  = new Color(0x31, 0xC2, 0x7C);

    /* V4.0 M1：扩展语义色（输入框 / 导航 / 表格 / 滚动条 / 阴影遮罩，随深浅整板切换） */
    public static Color C_INPUT_BG      = new Color(0xFF, 0xFF, 0xFF);   /* 输入框 / 下拉 / 编辑框底 */
    public static Color C_INPUT_BORDER  = new Color(0xDD, 0xE3, 0xEA);   /* 输入框描边 */
    public static Color C_NAV_BG        = new Color(0xFF, 0xFF, 0xFF);   /* 左侧导航底（纯白） */
    public static Color C_NAV_ACTIVE_BG = new Color(0xD9, 0xF2, 0xE6);   /* 导航选中底 */
    public static Color C_HOVER_BORDER  = new Color(0xC6, 0xCB, 0xD4);   /* 悬停描边 */
    public static Color C_SHADOW        = new Color(0x00, 0x00, 0x00, 82);  /* 悬浮窗 / 弹窗投影（32%） */
    public static Color C_OVERLAY       = new Color(0x00, 0x00, 0x00, 77);  /* 遮罩（30%） */
    public static Color C_SCROLL_TRACK  = new Color(0xF0, 0xF4, 0xF2);   /* 滚动条轨道 */
    public static Color C_TABLE_ALT     = new Color(0xF7, 0xFA, 0xF8);   /* 表格斑马纹 */
    public static Color C_HEADER_BG     = new Color(0xF2, 0xF5, 0xF4);   /* 表头 / 弹窗标题底 */

    /* 浅色板快照（applyTheme 遍历组件树比对用；随主题切换同步更新） */
    static Color L_BG      = new Color(0xF5, 0xF7, 0xF6);
    static Color L_PANEL   = new Color(0xFF, 0xFF, 0xFF);
    static Color L_PANEL2  = new Color(0xF0, 0xF4, 0xF2);
    static Color L_BORDER  = new Color(0xE2, 0xE6, 0xEC);
    static Color L_TEXT    = new Color(0x1F, 0x23, 0x29);
    static Color L_SUB     = new Color(0x8A, 0x92, 0xA3);
    static Color L_ACCENT  = new Color(0x31, 0xC2, 0x7C);
    static Color L_ACCENT2 = new Color(0x1F, 0xA6, 0x6B);
    static Color L_SELECT  = new Color(0xD9, 0xF2, 0xE6);
    static Color L_HOVER   = new Color(0xEC, 0xF2, 0xF9);
    static Color L_PRESSED = new Color(0xE1, 0xEA, 0xF4);
    static Color L_LRC     = new Color(0x31, 0xC2, 0x7C);
    static Color L_INPUT_BG      = new Color(0xFF, 0xFF, 0xFF);
    static Color L_INPUT_BORDER  = new Color(0xDD, 0xE3, 0xEA);
    static Color L_NAV_BG        = new Color(0xF0, 0xF4, 0xF2);
    static Color L_NAV_ACTIVE_BG = new Color(0xD9, 0xF2, 0xE6);
    static Color L_HOVER_BORDER  = new Color(0xC6, 0xCB, 0xD4);
    static Color L_SHADOW        = new Color(0x00, 0x00, 0x00, 82);
    static Color L_OVERLAY       = new Color(0x00, 0x00, 0x00, 77);
    static Color L_SCROLL_TRACK  = new Color(0xF0, 0xF4, 0xF2);
    static Color L_TABLE_ALT     = new Color(0xF7, 0xFA, 0xF8);
    static Color L_HEADER_BG     = new Color(0xF2, 0xF5, 0xF4);

    /** 深浅两值取一：自绘组件在 paint 时用 col(浅色值, 深色值) 自动跟随主题 */
    public static Color col(int light, int darkVal) {
        return dark ? new Color(darkVal) : new Color(light);
    }

    /** 切换主题（主色调），保留当前深浅模式 */
    public static void setTheme(int idx) {
        if (idx < 0 || idx >= ACCENTS.length) idx = 0;
        themeIndex = idx;
        setDark(dark);
    }

    /* 切换前的旧色快照：refreshThemeAll 遍历组件树时按"旧值→新值"重映射，解决切深浅后普通组件颜色不刷新 */
    static Color OLD_BG, OLD_PANEL, OLD_PANEL2, OLD_BORDER, OLD_TEXT, OLD_SUB;
    static Color OLD_HOVER, OLD_PRESSED, OLD_ACCENT, OLD_ACCENT2, OLD_SELECT, OLD_LRC;
    static Color OLD_INPUT_BG, OLD_INPUT_BORDER, OLD_NAV_BG, OLD_NAV_ACTIVE_BG, OLD_HOVER_BORDER;
    static Color OLD_SHADOW, OLD_OVERLAY, OLD_SCROLL_TRACK, OLD_TABLE_ALT, OLD_HEADER_BG;

    /** 旧主题色 → 新主题色重映射（组件当前颜色若等于任一旧语义色，则替换为新语义色；否则原样返回） */
    public static Color remap(Color c) {
        if (c == null) return null;
        if (c.equals(OLD_BG))      return C_BG;
        if (c.equals(OLD_PANEL))   return C_PANEL;
        if (c.equals(OLD_PANEL2))  return C_PANEL2;
        if (c.equals(OLD_BORDER))  return C_BORDER;
        if (c.equals(OLD_TEXT))    return C_TEXT;
        if (c.equals(OLD_SUB))     return C_SUB;
        if (c.equals(OLD_HOVER))   return C_HOVER;
        if (c.equals(OLD_PRESSED)) return C_PRESSED;
        if (c.equals(OLD_ACCENT))  return C_ACCENT;
        if (c.equals(OLD_ACCENT2)) return C_ACCENT2;
        if (c.equals(OLD_SELECT))  return C_SELECT;
        if (c.equals(OLD_LRC))     return C_LRC_ACT;
        if (c.equals(OLD_INPUT_BG))      return C_INPUT_BG;
        if (c.equals(OLD_INPUT_BORDER))  return C_INPUT_BORDER;
        if (c.equals(OLD_NAV_BG))        return C_NAV_BG;
        if (c.equals(OLD_NAV_ACTIVE_BG)) return C_NAV_ACTIVE_BG;
        if (c.equals(OLD_HOVER_BORDER))  return C_HOVER_BORDER;
        if (c.equals(OLD_SHADOW))        return C_SHADOW;
        if (c.equals(OLD_OVERLAY))       return C_OVERLAY;
        if (c.equals(OLD_SCROLL_TRACK))  return C_SCROLL_TRACK;
        if (c.equals(OLD_TABLE_ALT))     return C_TABLE_ALT;
        if (c.equals(OLD_HEADER_BG))     return C_HEADER_BG;
        return c;
    }

    /** V4.0：当前是否深色模式 */
    public static boolean isDark() { return dark; }

    /** 整板切换主题（不刷组件树；组件树刷新由主类负责） */
    public static void setDark(boolean d) {
        /* 保存旧色快照（在更新前） */
        OLD_BG = C_BG; OLD_PANEL = C_PANEL; OLD_PANEL2 = C_PANEL2; OLD_BORDER = C_BORDER;
        OLD_TEXT = C_TEXT; OLD_SUB = C_SUB; OLD_HOVER = C_HOVER; OLD_PRESSED = C_PRESSED;
        OLD_ACCENT = C_ACCENT; OLD_ACCENT2 = C_ACCENT2; OLD_SELECT = C_SELECT; OLD_LRC = C_LRC_ACT;
        OLD_INPUT_BG = C_INPUT_BG; OLD_INPUT_BORDER = C_INPUT_BORDER; OLD_NAV_BG = C_NAV_BG;
        OLD_NAV_ACTIVE_BG = C_NAV_ACTIVE_BG; OLD_HOVER_BORDER = C_HOVER_BORDER;
        OLD_SHADOW = C_SHADOW; OLD_OVERLAY = C_OVERLAY;
        OLD_SCROLL_TRACK = C_SCROLL_TRACK; OLD_TABLE_ALT = C_TABLE_ALT; OLD_HEADER_BG = C_HEADER_BG;
        dark = d;
        if (d) {
            if (themeIndex == 4) {
                /* 专业深灰：DAW 深灰蓝底 */
                C_BG       = new Color(0x10, 0x13, 0x17);   /* 窗口根底 */
                C_PANEL    = new Color(0x18, 0x1C, 0x22);   /* 面板 */
                C_PANEL2   = new Color(0x20, 0x25, 0x2C);   /* 次级面板/悬停底 */
                C_BORDER   = new Color(0x2A, 0x31, 0x3B);   /* 分隔线 */
                C_TEXT     = new Color(0xF0, 0xF3, 0xF8);   /* 主文字：更亮 */
                C_SUB      = new Color(0xAA, 0xB5, 0xC3);   /* 次要文字：提亮一档，保证可读 */
                C_HOVER    = new Color(0x26, 0x2C, 0x35);
                C_PRESSED  = new Color(0x2E, 0x36, 0x41);
            } else {
                C_BG       = new Color(0x0F, 0x0F, 0x12);   /* 窗口根底：近纯黑 */
                C_PANEL    = new Color(0x16, 0x16, 0x19);   /* 面板：黑（略亮一档区分层级） */
                C_PANEL2   = new Color(0x1E, 0x1E, 0x22);   /* 次级面板/悬停底 */
                C_BORDER   = new Color(0x28, 0x28, 0x2E);
                C_TEXT     = new Color(0xF5, 0xF5, 0xF7);   /* 主文字：纯白 */
                C_SUB      = new Color(0x96, 0x98, 0x9E);   /* 次要文字：灰 */
                C_HOVER    = new Color(0x22, 0x22, 0x27);
                C_PRESSED  = new Color(0x2A, 0x2A, 0x31);
            }
            C_DANGER   = new Color(0xF0, 0x6A, 0x6A);
            C_WARN     = new Color(0xEF, 0xAF, 0x4D);
            /* V4.0 扩展语义色：深色板（各主题统一 DAW 深灰系） */
            C_INPUT_BG      = new Color(0x1E, 0x24, 0x2E);
            C_INPUT_BORDER  = new Color(0x34, 0x34, 0x3A);
            C_NAV_BG        = new Color(0x16, 0x1B, 0x22);
            C_NAV_ACTIVE_BG = new Color(0x1F, 0x3A, 0x2E);
            C_HOVER_BORDER  = new Color(0x4A, 0x55, 0x60);
            C_SHADOW        = new Color(0x00, 0x00, 0x00, 140);
            C_OVERLAY       = new Color(0x00, 0x00, 0x00, 140);
            C_SCROLL_TRACK  = new Color(0x23, 0x2A, 0x33);
            C_TABLE_ALT     = new Color(0x1A, 0x20, 0x28);
            C_HEADER_BG     = new Color(0x22, 0x29, 0x32);
        } else {
            C_BG       = L_BG;
            C_PANEL    = L_PANEL;
            C_PANEL2   = L_PANEL2;
            C_BORDER   = L_BORDER;
            C_TEXT     = L_TEXT;
            C_SUB      = L_SUB;
            C_HOVER    = L_HOVER;
            C_PRESSED  = L_PRESSED;
            C_DANGER   = new Color(0xE5, 0x5B, 0x5B);
            C_WARN     = new Color(0xE8, 0xA3, 0x3C);
            /* V4.0 扩展语义色：浅色板 */
            C_INPUT_BG      = L_INPUT_BG;
            C_INPUT_BORDER  = L_INPUT_BORDER;
            C_NAV_BG        = L_NAV_BG;
            C_NAV_ACTIVE_BG = L_NAV_ACTIVE_BG;
            C_HOVER_BORDER  = L_HOVER_BORDER;
            C_SHADOW        = L_SHADOW;
            C_OVERLAY       = L_OVERLAY;
            C_SCROLL_TRACK  = L_SCROLL_TRACK;
            C_TABLE_ALT     = L_TABLE_ALT;
            C_HEADER_BG     = L_HEADER_BG;
        }
        int[] a = ACCENTS[themeIndex];
        if (d) {
            C_ACCENT   = new Color(a[4]);   /* 深色下主色更亮 */
            C_ACCENT2  = new Color(a[5]);
            C_SELECT   = new Color(a[6]);
            C_LRC_ACT  = new Color(a[7]);
        } else {
            C_ACCENT   = new Color(a[0]);
            C_ACCENT2  = new Color(a[1]);
            C_SELECT   = new Color(a[2]);
            C_LRC_ACT  = new Color(a[3]);
        }
        /* 同步浅色快照（切肤后 applyTheme 比对基准随之更新） */
        L_ACCENT   = new Color(a[0]);
        L_ACCENT2  = new Color(a[1]);
        L_SELECT   = new Color(a[2]);
        L_LRC      = new Color(a[3]);
    }
}
