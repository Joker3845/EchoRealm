package audio.player;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.basic.*;
import static audio.player.Theme.*;

class BackgroundPanel extends JPanel {
    private Image wallpaper;   /* 主界面壁纸（null=纯渐变底） */

    BackgroundPanel() {
        setOpaque(true);
    }

    /** 设置主界面壁纸（null=清除壁纸回到纯渐变） */
    public void setWallpaper(Image img) {
        this.wallpaper = img;
        repaint();
    }

    public Image getWallpaper() { return wallpaper; }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        int w = getWidth(), h = getHeight();
        /* 第一步：先铺满渐变底色（防残影关键：整个矩形先清屏） */
        if (Theme.dark) {
            g2.setPaint(new GradientPaint(0, 0, new Color(0x0D, 0x10, 0x14),
                    w, h, new Color(0x12, 0x16, 0x1C)));
        } else {
            g2.setPaint(new GradientPaint(0, 0, new Color(0xF7, 0xF8, 0xFA),
                    w, h, new Color(0xFF, 0xFF, 0xFF)));
        }
        g2.fillRect(0, 0, w, h);
        /* 第二步：壁纸等比裁剪铺满（cover 模式，不变形） */
        if (wallpaper != null && wallpaper.getWidth(null) > 0) {
            int iw = wallpaper.getWidth(null), ih = wallpaper.getHeight(null);
            double scale = Math.max((double) w / iw, (double) h / ih);
            int dw = (int) (iw * scale), dh = (int) (ih * scale);
            int dx = (w - dw) / 2, dy = (h - dh) / 2;
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(wallpaper, dx, dy, dw, dh, null);
            /* 第三步：罩一层半透明白色遮罩（浅色主题），保证文字可读 */
            if (!Theme.dark) {
                g2.setColor(new Color(255, 255, 255, 110));
                g2.fillRect(0, 0, w, h);
            } else {
                g2.setColor(new Color(13, 16, 20, 80));
                g2.fillRect(0, 0, w, h);
            }
        }
        g2.dispose();
    }
}
