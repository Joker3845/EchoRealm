package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class ModernSliderUI extends javax.swing.plaf.basic.BasicSliderUI {
    private boolean trackOnly;

    ModernSliderUI(JSlider s, boolean trackOnly) {
        super(s);
        this.trackOnly = trackOnly;
    }

    @Override
    public void paintTrack(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int h = 5;
        if (slider.getOrientation() == SwingConstants.HORIZONTAL) {
            int y = (slider.getHeight() - h) / 2;
            g2.setColor(Theme.col(0xE5E8EF, 0x232A33));
            g2.fillRoundRect(trackRect.x, y, trackRect.width, h, h, h);
            int fillW = (int) (trackRect.width * slider.getValue() / (double) (slider.getMaximum() - slider.getMinimum()));
            g2.setPaint(new GradientPaint(0, 0, C_ACCENT, fillW, 0, C_ACCENT2));
            g2.fillRoundRect(trackRect.x, y, fillW, h, h, h);
        } else {
            int w = 5;
            int x = (slider.getWidth() - w) / 2;
            g2.setColor(Theme.col(0xE5E8EF, 0x232A33));
            g2.fillRoundRect(x, trackRect.y, w, trackRect.height, w, w);
            int fillH = (int) (trackRect.height * (slider.getValue() - slider.getMinimum())
                    / (double) (slider.getMaximum() - slider.getMinimum()));
            g2.setPaint(new GradientPaint(0, trackRect.y + trackRect.height, C_ACCENT, 0, trackRect.y + trackRect.height - fillH, C_ACCENT2));
            g2.fillRoundRect(x, trackRect.y + trackRect.height - fillH, w, fillH, w, w);
        }
        g2.dispose();
    }

    @Override
    public void paintThumb(Graphics g) {
        if (trackOnly) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int d = 14;
        int x = thumbRect.x + (thumbRect.width - d) / 2;
        int y = thumbRect.y + (thumbRect.height - d) / 2;
        /* 外发光 */
        g2.setColor(new Color(0x31, 0xC2, 0x7C, 50));
        g2.fillOval(x - 2, y - 2, d + 4, d + 4);
        /* 渐变圆钮 */
        g2.setPaint(new GradientPaint(0, 0, C_ACCENT, d, d, C_ACCENT2));
        g2.fillOval(x, y, d, d);
        g2.setColor(new Color(255, 255, 255, 200));
        g2.fillOval(x + 4, y + 4, d - 8, d - 8);
        g2.dispose();
    }

    @Override
    public void paint(Graphics g, JComponent c) {
        super.paint(g, c);
    }
}
