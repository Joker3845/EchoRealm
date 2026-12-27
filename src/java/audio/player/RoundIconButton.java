package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import static audio.player.Theme.*;

class RoundIconButton extends JButton {
    enum IconType { PREV, PLAY, PAUSE, STOP, NEXT }

    private boolean hover = false;
    private boolean pressed = false;
    private String tip;
    private IconType type;

    RoundIconButton(IconType type, String tip) {
        super("");
        this.type = type;
        this.tip = tip;
        setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        setForeground(Color.WHITE);
        setFocusPainted(false);
        setBorderPainted(false);
        setContentAreaFilled(false);
        setPreferredSize(new Dimension(42, 42));
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        setToolTipText(tip);
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            public void mouseExited(MouseEvent e) { hover = false; pressed = false; repaint(); }
            public void mousePressed(MouseEvent e) { pressed = true; repaint(); }
            public void mouseReleased(MouseEvent e) { pressed = false; repaint(); }
        });
    }

    void setIconType(IconType t) { if (t != type) { type = t; repaint(); } }   /* 4.0.1：仅类型变化才重绘，避免 tick 每 500ms 强制闪烁 */

    IconType getIconType() { return type; }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        int d = Math.min(w, h) - 4;
        int x = (w - d) / 2, y = (h - d) / 2;
        boolean main = (type == IconType.PLAY || type == IconType.PAUSE);
        /* 圆润纯色圆底（去掉外发光与高光"边边"）：主键蓝紫渐变，其余深灰 */
        if (main) {
            Color a1 = C_ACCENT, a2 = C_ACCENT2;
            if (pressed) a1 = a1.darker();
            g2.setPaint(new GradientPaint(0, 0, a1, d, d, a2));
        } else {
            Color c = hover ? Theme.col(0xE2E6EE, 0x2A313B) : Theme.col(0xEDEFF3, 0x242B34);
            if (pressed) c = Theme.C_PRESSED;
            g2.setColor(c);
        }
        g2.fillOval(x, y, d, d);
        g2.setColor(main ? Color.WHITE : Theme.col(0x3A414E, 0xC6CDD8));
        drawIcon(g2, x, y, d);
        g2.dispose();
    }

    private void drawIcon(Graphics2D g2, int x, int y, int d) {
        double cx = x + d / 2.0, cy = y + d / 2.0;
        double s = d * 0.16;      /* 基本单位 */
        switch (type) {
            case PLAY: {
                int[] xs = {(int) (cx - s), (int) (cx - s), (int) (cx + s * 1.4)};
                int[] ys = {(int) (cy - s * 1.2), (int) (cy + s * 1.2), (int) cy};
                g2.fillPolygon(xs, ys, 3);
                break;
            }
            case PAUSE: {
                double bw = s * 0.75;
                g2.fillRoundRect((int) (cx - s * 1.5), (int) (cy - s * 1.3), (int) bw, (int) (s * 2.6), 2, 2);
                g2.fillRoundRect((int) (cx + s * 1.5 - bw), (int) (cy - s * 1.3), (int) bw, (int) (s * 2.6), 2, 2);
                break;
            }
            case STOP: {
                double sq = s * 2.2;
                g2.fillRoundRect((int) (cx - sq / 2), (int) (cy - sq / 2), (int) sq, (int) sq, 3, 3);
                break;
            }
            case PREV: {
                double bw = s * 0.55;
                g2.fillRoundRect((int) (cx + s * 1.2 - bw), (int) (cy - s * 1.3), (int) bw, (int) (s * 2.6), 2, 2);
                int[] xs = {(int) (cx + s * 0.9), (int) (cx + s * 0.9), (int) (cx - s * 1.3)};
                int[] ys = {(int) (cy - s * 1.2), (int) (cy + s * 1.2), (int) cy};
                g2.fillPolygon(xs, ys, 3);
                break;
            }
            case NEXT: {
                double bw = s * 0.55;
                g2.fillRoundRect((int) (cx - s * 1.2), (int) (cy - s * 1.3), (int) bw, (int) (s * 2.6), 2, 2);
                int[] xs = {(int) (cx - s * 0.9), (int) (cx - s * 0.9), (int) (cx + s * 1.3)};
                int[] ys = {(int) (cy - s * 1.2), (int) (cy + s * 1.2), (int) cy};
                g2.fillPolygon(xs, ys, 3);
                break;
            }
        }
    }
}
