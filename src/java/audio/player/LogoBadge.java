package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class LogoBadge extends JPanel {
    LogoBadge() {
        setOpaque(false);
        setPreferredSize(new Dimension(38, 38));
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int w = getWidth(), h = getHeight();
        int d = Math.min(w, h) - 4;
        int x = (w - d) / 2, y = (h - d) / 2;
        g2.setColor(new Color(0x31, 0xC2, 0x7C, 55));
        g2.fillRoundRect(x - 3, y - 3, d + 6, d + 6, 16, 16);
        g2.setPaint(new GradientPaint(0, 0, C_ACCENT, w, h, C_ACCENT2));
        g2.fillRoundRect(x, y, d, d, 12, 12);
        g2.setColor(new Color(255, 255, 255, 70));
        g2.fillRoundRect(x + 3, y + 3, d - 6, d / 3, 8, 8);
        g2.setColor(new Color(0xA6, 0xAD, 0xBA));
        g2.setFont(new Font("Segoe UI Symbol", Font.BOLD, 21));
        FontMetrics fm = g2.getFontMetrics();
        String s = "♪";
        g2.drawString(s, x + (d - fm.stringWidth(s)) / 2, y + (d - fm.getHeight()) / 2 + fm.getAscent() + 1);
        g2.dispose();
    }
}
