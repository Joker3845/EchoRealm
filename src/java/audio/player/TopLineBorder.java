package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class TopLineBorder extends javax.swing.border.EmptyBorder {
    TopLineBorder(int top, int left, int bottom, int right) { super(top, left, bottom, right); }

    @Override
    public void paintBorder(Component c, Graphics g, int x, int y, int width, int height) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Theme.col(0xE5E8EF, 0x2A313B));
        g2.fillRoundRect(x, y, width, 1, 1, 1);
        g2.dispose();
    }
}
