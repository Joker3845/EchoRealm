package audio.player;

import java.io.File;

/**
 * 混音台 4.0 · 效果器链 2.0（规划大1）
 * 链式顺序：失真(Drive, tanh 饱和) → 滤波器(低通/高通, 一阶 IIR) → 相位反转(左声道翻转)
 * 作用于混音产物（playWithPost 后处理链尾部），任一节点关闭自动跳过。
 */
public class EffectChainEngine {

    /**
     * @param in        输入 WAV
     * @param out       输出 WAV
     * @param drive     失真 Drive 0-100（0=关闭）
     * @param filterMode 0=关 1=低通 2=高通
     * @param cutoff    滤波截止频率 Hz
     * @param phaseFlip 相位反转开关
     */
    public static boolean process(File in, File out, double drive, int filterMode, double cutoff, boolean phaseFlip) {
        try {
            int[] sr = new int[1];
            float[][] d = MasteringEngine.readWav(in, sr);
            int n = d[0].length;
            /* 1. 失真：tanh 饱和（软削波，保留过载音乐感） */
            if (drive > 0.5) {
                double k = 1 + drive / 30.0;
                for (int c = 0; c < d.length; c++) {
                    for (int i = 0; i < n; i++) d[c][i] = (float) Math.tanh(d[c][i] * k);
                }
            }
            /* 2. 滤波器：一阶 IIR 低通/高通 */
            if (filterMode != 0 && cutoff > 20) {
                double dt = 1.0 / sr[0];
                double rc = 1.0 / (2 * Math.PI * cutoff);
                double a = dt / (rc + dt);
                for (int c = 0; c < d.length; c++) {
                    double acc = 0;
                    for (int i = 0; i < n; i++) {
                        acc += a * (d[c][i] - acc);
                        d[c][i] = (float) (filterMode == 1 ? acc : d[c][i] - acc);
                    }
                }
            }
            /* 3. 相位反转：左声道相位翻转（与右声道形成反相/拓宽听感） */
            if (phaseFlip && d.length >= 2) {
                for (int i = 0; i < n; i++) d[0][i] = -d[0][i];
            }
            MasteringEngine.writeWav16(out, d, sr[0]);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
