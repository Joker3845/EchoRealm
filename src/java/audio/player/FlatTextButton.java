package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import static audio.player.Theme.*;

class FlatTextButton extends JButton {
    private Color normal;
    private boolean hover = false;
    private boolean pressed = false;

    FlatTextButton(String text, Color normal) {
        super(text);
        this.normal = normal;
        setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        setForeground(normal);
        setFocusPainted(false);
        setBorderPainted(false);
        setContentAreaFilled(false);
        setOpaque(false);
        setBackground(new Color(0, 0, 0, 0));   /* 透明背景：Windows LAF 下 JButton 默认白底会露出来 */
        setBorder(new EmptyBorder(8, 2, 0, 2));
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            public void mouseExited(MouseEvent e) { hover = false; pressed = false; repaint(); }
            public void mousePressed(MouseEvent e) { pressed = true; repaint(); }
            public void mouseReleased(MouseEvent e) { pressed = false; repaint(); }
        });
    }

    @Override
    protected void paintComponent(Graphics g) {
        Color paintNormal = Theme.remap(normal);   /* 切主题后旧色动态映射回新语义色 */
        if (pressed) paintNormal = paintNormal.darker();
        setForeground(hover ? paintNormal.brighter() : paintNormal);
        super.paintComponent(g);
    }
}
