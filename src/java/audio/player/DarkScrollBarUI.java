package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class DarkScrollBarUI extends BasicScrollBarUI {        @Override
    protected void configureScrollBarColors() {
        /* thumbColor 在 UI install 时只固化一次；深浅主题切换后不刷新，
           因此 paint 阶段动态取色（见 paintThumb/paintTrack），这里仅保证默认值 */
        thumbColor = Theme.col(0xC9CFD8, 0xE8EAEE);   /* 浅色灰滑块 / 深色亮白滑块 */
        trackColor = C_PANEL;
    }

    @Override
    protected JButton createDecreaseButton(int o) { return new JButton() {{ setPreferredSize(new Dimension(0, 0)); }}; }
    @Override
    protected JButton createIncreaseButton(int o) { return new JButton() {{ setPreferredSize(new Dimension(0, 0)); }}; }

    @Override
    protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Theme.isDark() ? Theme.C_PANEL : new Color(0xF0, 0xF4, 0xF2));
        g2.fillRect(r.x, r.y, r.width, r.height);
        g2.dispose();
    }

    @Override
    protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Color tc = Theme.isDark() ? new Color(0xE8, 0xEA, 0xEE) : new Color(0xC9, 0xCF, 0xD8);   /* 深色亮白滑块 */
        if (isThumbRollover()) tc = Theme.isDark() ? Color.WHITE : Theme.C_HOVER_BORDER;
        g2.setColor(tc);
        g2.fillRoundRect(r.x, r.y, r.width, r.height, 8, 8);
        g2.dispose();
    }
}
