package audio.player;

import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import javax.swing.*;
import static audio.player.Theme.*;

/**
 * 专业电平表（3.0 组件库）：实时电平条 + 峰值保持线，绿→黄→红分段，
 * 供混音台 / KTV / 录音监听复用。level 取值 0.0–1.0（clamp）。
 */
class LevelMeter extends JComponent {
    private double level = 0.0;
    private double peak  = 0.0;
    private boolean vertical = true;

    /* 分段阈值（绿区 0–0.7，黄区 0.7–0.9，红区 0.9–1.0） */
    private static final double T_YELLOW = 0.7, T_RED = 0.9;

    LevelMeter() { this(true); }

    LevelMeter(boolean vertical) {
        this.vertical = vertical;
        setOpaque(false);
    }

    /** 实时电平（0–1，自动 clamp） */
    public void setLevel(double v) {
        double n = clamp(v);
        if (n > level) {
            level = n;
            if (n > peak) peak = n;
        } else {
            level = n;
        }
        repaint();
    }

    /** 峰值（可外部复位为 0） */
    public void setPeak(double v) { peak = clamp(v); repaint(); }
    public double getLevel() { return level; }
    public double getPeak()  { return peak; }

    private static double clamp(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();

        /* 轨道底 */
        g2.setColor(C_PANEL2);
        if (vertical) g2.fill(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, 6, 6));
        else          g2.fill(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, 6, 6));

        /* 填充区（按阈值分色，分段绘制） */
        if (vertical) {
            int y0 = 2, y1 = h - 2;
            int fillH = (int) Math.round((y1 - y0) * level);
            if (fillH > 0) {
                int top = y1 - fillH;
                /* 绿段 */
                int greenH = (int) Math.round((y1 - y0) * Math.min(level, T_YELLOW));
                if (greenH > 0) {
                    g2.setColor(C_ACCENT);
                    g2.fill(new RoundRectangle2D.Double(2, y1 - greenH, w - 4, greenH, 4, 4));
                }
                if (level > T_YELLOW) {
                    int yellowH = (int) Math.round((y1 - y0) * (Math.min(level, T_RED) - T_YELLOW));
                    if (yellowH > 0) {
                        g2.setColor(C_WARN);
                        g2.fill(new RoundRectangle2D.Double(2, y1 - greenH - yellowH, w - 4, yellowH, 4, 4));
                    }
                }
                if (level > T_RED) {
                    int redH = (int) Math.round((y1 - y0) * (level - T_RED));
                    if (redH > 0) {
                        g2.setColor(C_DANGER);
                        g2.fill(new RoundRectangle2D.Double(2, y1 - greenH - (int) Math.round((y1 - y0) * (T_RED - T_YELLOW)) - redH, w - 4, redH, 4, 4));
                    }
                }
                /* 峰值线 */
                if (peak > 0) {
                    int py = y1 - (int) Math.round((y1 - y0) * peak);
                    g2.setColor(C_TEXT);
                    g2.fill(new RoundRectangle2D.Double(2, py - 1, w - 4, 2, 2, 2));
                }
            }
        } else {
            int x0 = 2, x1 = w - 2;
            int fillW = (int) Math.round((x1 - x0) * level);
            if (fillW > 0) {
                int greenW = (int) Math.round((x1 - x0) * Math.min(level, T_YELLOW));
                if (greenW > 0) {
                    g2.setColor(C_ACCENT);
                    g2.fill(new RoundRectangle2D.Double(x0, 2, greenW, h - 4, 4, 4));
                }
                if (level > T_YELLOW) {
                    int yellowW = (int) Math.round((x1 - x0) * (Math.min(level, T_RED) - T_YELLOW));
                    if (yellowW > 0) {
                        g2.setColor(C_WARN);
                        g2.fill(new RoundRectangle2D.Double(x0 + greenW, 2, yellowW, h - 4, 4, 4));
                    }
                }
                if (level > T_RED) {
                    int redW = (int) Math.round((x1 - x0) * (level - T_RED));
                    if (redW > 0) {
                        g2.setColor(C_DANGER);
                        g2.fill(new RoundRectangle2D.Double(x0 + (int) Math.round((x1 - x0) * T_RED), 2, redW, h - 4, 4, 4));
                    }
                }
                if (peak > 0) {
                    int px = x0 + (int) Math.round((x1 - x0) * peak);
                    g2.setColor(C_TEXT);
                    g2.fill(new RoundRectangle2D.Double(px - 1, 2, 2, h - 4, 2, 2));
                }
            }
        }

        /* 描边 */
        g2.setColor(C_BORDER);
        if (vertical) g2.draw(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, 6, 6));
        else          g2.draw(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, 6, 6));
        g2.dispose();
    }
}
