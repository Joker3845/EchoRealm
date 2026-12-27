package audio.player;

import javax.swing.border.AbstractBorder;
import java.awt.*;

/** 圆角线框边框：QQ 音乐式卡片描边（圆角 + 细线），用于右栏卡片/面板分区。
 *  支持深浅双色：构造传入浅色与深色，paint 时按当前主题自动选，切主题不重设也生效。 */
public class RoundedLineBorder extends AbstractBorder {
    private final Color color;      /* 浅色板颜色 */
    private final Color darkColor;  /* 深色板颜色（可为 null=与浅色相同） */
    private final int radius;
    private final int thickness;

    public RoundedLineBorder(Color c, int r) {
        this(c, null, r, 1);
    }

    public RoundedLineBorder(Color c, Color dc, int r) {
        this(c, dc, r, 1);
    }

    public RoundedLineBorder(Color c, Color dc, int r, int t) {
        color = c;
        darkColor = dc;
        radius = r;
        thickness = t;
    }

    @Override
    public void paintBorder(Component c, Graphics g, int x, int y, int w, int h) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Theme.dark && darkColor != null ? darkColor : color);
        g2.setStroke(new BasicStroke(thickness));
        g2.drawRoundRect(x, y, w - 1, h - 1, radius, radius);
        g2.dispose();
    }

    @Override
    public Insets getBorderInsets(Component c) {
        return new Insets(thickness, thickness, thickness, thickness);
    }
}
