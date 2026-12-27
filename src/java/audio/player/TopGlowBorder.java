package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class TopGlowBorder extends javax.swing.border.LineBorder {
    private final int radius;

    TopGlowBorder(int radius) {
        super(new Color(0xE5, 0xE8, 0xEF), 1, true);
        this.radius = radius;
    }

    @Override
    public void paintBorder(Component c, Graphics g, int x, int y, int width, int height) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int r = radius, w = width - 1, h = height - 1;
        g2.setColor(new Color(0xE5, 0xE8, 0xEF));
        g2.drawRoundRect(x, y, w, h, r, r);
        g2.dispose();
    }
}
