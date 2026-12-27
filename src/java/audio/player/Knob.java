package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import javax.swing.*;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import javax.swing.event.EventListenerList;
import static audio.player.Theme.*;

/**
 * 专业旋钮（3.0 组件库）：-135°~+135° 弧线旋钮，垂直拖拽调值、
 * 滚轮微调、双击复位，带 ChangeListener。value 0.0–1.0。
 */
class Knob extends JComponent {
    private double value = 0.5;
    private double defaultVal = 0.5;
    private final EventListenerList listeners = new EventListenerList();

    private static final double ANGLE_MIN = -135.0, ANGLE_MAX = 135.0;

    Knob() {
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { lastY = e.getYOnScreen(); }
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) setValue(defaultVal);
            }
        });
        addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                int dy = lastY - e.getYOnScreen();
                lastY = e.getYOnScreen();
                setValue(value + dy * 0.008);
            }
        });
        addMouseWheelListener(e -> setValue(value - e.getPreciseWheelRotation() * 0.05));
    }

    private int lastY = 0;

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
        int cx = w / 2, cy = h / 2;
        int r = Math.min(w, h) / 2 - 4;

        /* 底环 */
        g2.setColor(C_PANEL2);
        g2.fill(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));

        /* 弧线（从 -135° 到当前角度，绿色） */
        double angle = ANGLE_MIN + (ANGLE_MAX - ANGLE_MIN) * value;
        double extent = angle - ANGLE_MIN;
        if (extent > 1) {
            g2.setStroke(new BasicStroke(Math.max(2.5f, r * 0.18f)));
            g2.setColor(C_ACCENT);
            g2.draw(new Arc2D.Double(cx - r * 0.82, cy - r * 0.82, r * 1.64, r * 1.64,
                    -90 + ANGLE_MIN, extent, Arc2D.OPEN));
        }

        /* 指示线 */
        double rad = Math.toRadians(-90 + angle);
        int lx = (int) Math.round(cx + Math.cos(rad) * r * 0.62);
        int ly = (int) Math.round(cy + Math.sin(rad) * r * 0.62);
        g2.setStroke(new BasicStroke(2f));
        g2.setColor(C_TEXT);
        g2.drawLine(cx, cy, lx, ly);

        /* 中心圆钮 */
        int cr = Math.max(3, r / 3);
        g2.setPaint(new GradientPaint(cx - cr, cy - cr, Theme.col(0xFDFDFD, 0x3A4350),
                cx + cr, cy + cr, Theme.col(0xC9CED6, 0x1E242C)));
        g2.fill(new Ellipse2D.Double(cx - cr, cy - cr, cr * 2, cr * 2));
        g2.setColor(C_BORDER);
        g2.draw(new Ellipse2D.Double(cx - cr, cy - cr, cr * 2, cr * 2));
        g2.dispose();
    }
}
