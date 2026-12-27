package audio.player;

import java.awt.*;
import javax.swing.*;
import static audio.player.Theme.*;

/**
 * 线性导航图标（3.0 专业风）：用 2px 圆角线条绘制，替换字符图标（♪♬✂ 等），
 * 颜色跟随主题，hover/选中由调用方改颜色。
 */
class NavIcon implements Icon {
    public static final int MUSIC = 0;   /* 音符 */
    public static final int CLOCK = 1;   /* 最近播放：时钟 */
    public static final int SPLIT = 2;   /* 已分离：双竖线+缺口 */
    public static final int AI    = 3;   /* AI 换声：芯片 */
    public static final int FAV   = 4;   /* 收藏：心 */
    public static final int REPORT = 5;  /* 听歌报告：三根柱状图 */

    private final int type;
    private final int size;
    private Color color;

    NavIcon(int type, int size, Color color) {
        this.type = type;
        this.size = size;
        this.color = color;
    }

    public void setColor(Color c) { color = c; }
    public Color getColor() { return color; }

    @Override public int getIconWidth()  { return size; }
    @Override public int getIconHeight() { return size; }

    @Override
    public void paintIcon(Component c, Graphics g, int x, int y) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g2.setColor(Theme.remap(color));   /* 切主题后旧色动态映射回新语义色 */
        g2.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        int s = size;
        int cx = x + s / 2, cy = y + s / 2;
        float r = s * 0.34f;

        switch (type) {
            case MUSIC: {   /* 音符：竖线 + 双圆点 */
                g2.drawLine(cx, y + 2, cx, y + s - 4);
                g2.fillOval(cx - 3, y + s - 6, 6, 6);
                g2.drawLine(cx, y + 2, cx + s / 2 - 2, y + 1);
                g2.fillOval(cx + s / 2 - 5, y - 1, 6, 6);
                break;
            }
            case CLOCK: {   /* 时钟：圆环 + 指针 */
                g2.drawOval(x + 3, y + 3, s - 6, s - 6);
                g2.drawLine(cx, cy, cx, y + s / 2 - 3);
                g2.drawLine(cx, cy, x + s - 5, cy);
                break;
            }
            case SPLIT: {   /* 分离：中间斜缺口 + 两侧线 */
                g2.drawLine(x + 2, y + 2, x + s - 2, y + s - 2);
                g2.drawLine(x + s / 2 - 1, y + 2, x + s / 2 + 2, y + 5);
                g2.drawLine(x + s / 2 - 2, y + s - 5, x + s / 2 + 1, y + s - 2);
                break;
            }
            case AI: {      /* 芯片：方形 + 内圈 + 引脚 */
                g2.drawRect(x + 5, y + 5, s - 10, s - 10);
                g2.drawRect(x + 8, y + 8, s - 16, s - 16);
                g2.drawLine(x + 2, y + 4, x + 5, y + 4);
                g2.drawLine(x + 2, y + s - 4, x + 5, y + s - 4);
                g2.drawLine(x + s - 5, y + 4, x + s - 2, y + 4);
                g2.drawLine(x + s - 5, y + s - 4, x + s - 2, y + s - 4);
                break;
            }
            case FAV: {     /* 心形：两条贝塞尔 */
                int hx = x + 3, hy = y + 4, hw = s - 6;
                g2.drawLine(hx + hw / 2, hy + hw - 2, hx + hw / 2, hy + hw - 2);
                java.awt.geom.Path2D.Float heart = new java.awt.geom.Path2D.Float();
                heart.moveTo(hx + hw / 2f, hy + hw - 3);
                heart.curveTo(hx, hy + hw - 9, hx, hy + 2, hx + hw / 2f, hy + 2);
                heart.curveTo(hx + hw, hy + 2, hx + hw, hy + hw - 9, hx + hw / 2f, hy + hw - 3);
                g2.draw(heart);
                break;
            }
            case REPORT: {  /* 柱状图：三根不同高度柱子 + 底线 */
                int bw = Math.max(3, s / 6);
                g2.drawLine(x + 2, y + s - 3, x + s - 2, y + s - 3);
                g2.fillRoundRect(x + 3, y + 2, bw, (int)((s - 8) * 0.55f), 1, 1);
                g2.fillRoundRect(x + s / 2 - bw / 2, y + s - (int)((s - 6) * 0.8f) - 3, bw, (int)((s - 6) * 0.8f), 1, 1);
                g2.fillRoundRect(x + s - 3 - bw, y + s - (int)((s - 8) * 0.35f) - 3, bw, (int)((s - 8) * 0.35f), 1, 1);
                break;
            }
            default: break;
        }
        g2.dispose();
    }
}
