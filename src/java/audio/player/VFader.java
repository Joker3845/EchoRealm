package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.RoundRectangle2D;
import javax.swing.*;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import javax.swing.event.EventListenerList;
import static audio.player.Theme.*;

/**
 * 专业竖直推子（3.0 组件库，混音台 Channel Strip 用）：
 * 渐变填充 + 可拖把手，滚轮微调，双击复位到 defaultVal，带 ChangeListener。
 * value 取值 0.0–1.0。
 */
class VFader extends JComponent {
    private double value = 0.8;
    private double defaultVal = 0.8;
    private final EventListenerList listeners = new EventListenerList();

    VFader() {
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { dragTo(e.getY()); }
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) { setValue(defaultVal); }
            }
        });
        addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) { dragTo(e.getY()); }
        });
        addMouseWheelListener(e -> {
            double delta = -e.getPreciseWheelRotation() * 0.04;
            setValue(value + delta);
        });
    }

    private void dragTo(int y) {
        int h = getHeight();
        if (h <= 2) return;
        double v = 1.0 - (y - 6) / (double) (h - 12);   /* 上下留 6px 把手行程 */
        setValue(v);
    }

    public void setValue(double v) {
        double n = v < 0 ? 0 : (v > 1 ? 1 : v);
        if (Math.abs(n - value) < 0.0005) return;
        value = n;
        fireStateChanged();
        repaint();
    }

    public double getValue() { return value; }
    public void setDefaultValue(double d) { defaultVal = d < 0 ? 0 : (d > 1 ? 1 : d); }

    public void addChangeListener(ChangeListener l) { listeners.add(ChangeListener.class, l); }
    public void removeChangeListener(ChangeListener l) { listeners.remove(ChangeListener.class, l); }

    private void fireStateChanged() {
        ChangeEvent ev = new ChangeEvent(this);
        for (ChangeListener l : listeners.getListeners(ChangeListener.class)) l.stateChanged(ev);
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        int cx = w / 2, trackW = Math.max(6, Math.min(12, w / 4));

        /* 刻度线（0/25/50/75/100%） */
        g2.setColor(C_BORDER);
        for (int i = 0; i <= 4; i++) {
            int y = 8 + (int) Math.round((h - 16) * (1.0 - i / 4.0));
            g2.drawLine(cx - trackW / 2 - 4, y, cx - trackW / 2 - 1, y);
        }

        /* 轨道 */
        g2.setColor(C_PANEL2);
        g2.fill(new RoundRectangle2D.Double(cx - trackW / 2.0, 8, trackW, h - 16, trackW, trackW));

        /* 渐变填充（底 → 当前值） */
        int fillTop = 8 + (int) Math.round((h - 16) * (1.0 - value));
        if (fillTop < h - 8) {
            int fillH = (h - 8) - fillTop;
            g2.setPaint(new GradientPaint(0, fillTop, C_ACCENT2, 0, h - 8, C_ACCENT));
            g2.fill(new RoundRectangle2D.Double(cx - trackW / 2.0, fillTop, trackW, fillH, trackW, trackW));
        }

        /* 把手 */
        int knobY = fillTop - 7;
        knobY = Math.max(8, Math.min(h - 8 - 14, knobY));
        g2.setPaint(new GradientPaint(0, knobY, Theme.col(0xFDFDFD, 0x3A4350), 0, knobY + 14, Theme.col(0xD8DCE2, 0x232A33)));
        g2.fill(new RoundRectangle2D.Double(cx - trackW / 2.0 - 2, knobY, trackW + 4, 14, 7, 7));
        g2.setColor(C_BORDER);
        g2.draw(new RoundRectangle2D.Double(cx - trackW / 2.0 - 2, knobY, trackW + 4, 14, 7, 7));
        g2.dispose();
    }
}
