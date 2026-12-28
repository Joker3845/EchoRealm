package audio.player;

import javax.swing.*;
import java.awt.*;

/**
 * 编曲台独立版入口：不开播放器也能作曲（正常窗口，有系统最小化/最大化）。
 * 运行：java -jar 编曲台.jar
 */
public class ComposerApp {
    public static void main(String[] a) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {}
        JFrame f = new JFrame("编曲台 — 多轨作曲（独立版）");
        f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        /* 窗口图标：钢琴图标（与 exe 图标一致；程序目录 / 安装根 composer\ 下找） */
        java.io.File ic = new java.io.File(AppPaths.APP_DIR, "composer\\piano_icon.png");
        if (!ic.exists()) ic = new java.io.File(AppPaths.APP_DIR, "..\\composer\\piano_icon.png");
        if (!ic.exists()) ic = new java.io.File(AppPaths.APP_DIR, "..\\..\\composer\\piano_icon.png");
        if (ic.exists()) f.setIconImage(new javax.swing.ImageIcon(ic.getAbsolutePath()).getImage());
        f.setContentPane(new ComposerPanel());
        f.setSize(1180, 760);                                /* 4.0.3：专业 DAW 宽幅窗口（原 1040x680） */
        f.setMinimumSize(new java.awt.Dimension(960, 600));  /* 最小尺寸：拖不扁、最大化正常 */
        f.pack();
        f.setLocationRelativeTo(null);
        f.setVisible(true);
    }
}
