package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import static audio.player.Theme.*;

class RoundedButton extends JButton {
    private Color base;
    private boolean hover = false;
    private boolean pressed = false;
    private boolean selected = false;

    /** 设置选中态（变蓝渐变） */
    public void setOn(boolean on) {
        this.selected = on;
        repaint();
    }

    RoundedButton(String text, Color base) {
        super(text);
        this.base = base;
        setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        /* 浅色底用深字，渐变主键保持白字 */
        setForeground(isDark(base) ? Color.WHITE : C_TEXT);
        setFocusPainted(false);
        setBorderPainted(false);
        setContentAreaFilled(false);
        setOpaque(false);
        setBackground(new Color(0, 0, 0, 0));   /* 透明背景：避免自绘后 Windows LAF 再画白色底 */
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            public void mouseExited(MouseEvent e) { hover = false; pressed = false; repaint(); }
            public void mousePressed(MouseEvent e) { pressed = true; repaint(); }
            public void mouseReleased(MouseEvent e) { pressed = false; repaint(); }
        });
    }

    void setChosen(boolean sel) { selected = sel; repaint(); }
    boolean isChosen() { return selected; }

    /** 主题跟随色：换肤后按钮底色自动用当前主题主色（分离/音效类功能按钮用） */
    void setFollowAccent(boolean f) { followAccent = f; repaint(); }

    private boolean followAccent = false;

    private static boolean isDark(Color c) {
        return (c.getRed() + c.getGreen() + c.getBlue()) < 380;
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        /* 切主题后 base 仍是旧 Color 对象：绘制时按旧色快照动态映射到新主题色 */
        Color paintBase = Theme.remap(base);
        /* V4.0：禁用态 = 半透明（不换色，保留层级） */
        if (!isEnabled()) {
            g2.setColor(new Color(paintBase.getRed(), paintBase.getGreen(), paintBase.getBlue(), 110));
            g2.fill(new RoundRectangle2D.Double(0, 0, w - 1, h - 1, Theme.RADIUS_MD, Theme.RADIUS_MD));
            setForeground(new Color(C_SUB.getRed(), C_SUB.getGreen(), C_SUB.getBlue(), 200));
            g2.dispose();
            super.paintComponent(g);
            return;
        }
        if (selected || followAccent) {
            /* 选中态 / 主题跟随：当前主题主色渐变 + 白字（换肤自动变色） */
            Color a1 = Theme.C_ACCENT, a2 = Theme.C_ACCENT2;
            if (hover) a1 = a1.brighter();
            if (pressed) a1 = a1.darker();
            g2.setPaint(new GradientPaint(0, 0, a1, w, h, a2));
            g2.fill(new RoundRectangle2D.Double(0, 0, w - 1, h - 1, Theme.RADIUS_MD, Theme.RADIUS_MD));
            setForeground(Color.WHITE);
        } else if (isDark(paintBase)) {
            /* 深色/主色底：渐变 */
            Color c1 = hover ? paintBase.brighter() : paintBase;
            Color c2 = new Color(paintBase.getRed(), paintBase.getGreen(), paintBase.getBlue()).darker();
            if (paintBase == C_ACCENT) c2 = C_ACCENT2;
            if (pressed) c1 = c1.darker();
            g2.setPaint(new GradientPaint(0, 0, c1, w, h, c2));
            g2.fill(new RoundRectangle2D.Double(0, 0, w - 1, h - 1, Theme.RADIUS_MD, Theme.RADIUS_MD));
            setForeground(Color.WHITE);
        } else {
            /* 浅色底：纯色圆角（悬停变浅绿 / 按压更深） */
            Color basePaint = paintBase;
            if (pressed) basePaint = Theme.C_PRESSED;
            g2.setColor(hover ? Theme.col(0xE2F5EC, 0x1F3A2E) : basePaint);
            g2.fill(new RoundRectangle2D.Double(0, 0, w - 1, h - 1, Theme.RADIUS_MD, Theme.RADIUS_MD));
            setForeground(C_TEXT);
        }
        g2.dispose();
        super.paintComponent(g);
    }
}
