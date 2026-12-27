package audio.player;

import java.io.File;

/**
 * 混音台 4.0 · 侧链压缩系统（规划大6）
 * 经典 ducking：触发轨（如人声）音量包络超过阈值时，自动压低目标轨（整体混音）增益，
 * 实现"人声出现 → 伴奏让位"。参数：阈值(dB)、启动(attack)、释放(release)、压缩深度(0-1)。
 */
public class SideChainEngine {

    /**
     * @param target   目标文件（被压缩：整体混音）
     * @param trigger  触发文件（包络源：任一分轨）
     * @param out      输出文件
     * @param threshDb 阈值 -40..-10 dB（触发轨包络超过则开始压缩）
     * @param attMs    启动时间 ms（压缩生效速度）
     * @param relMs    释放时间 ms（恢复速度）
     * @param depth    压缩深度 0-1（0=不压，1=完全压到阈值）
     */
    public static boolean process(File target, File trigger, File out, double threshDb, double attMs, double relMs, double depth) {
        try {
            int[] srT = new int[1], srG = new int[1];
            float[][] t = MasteringEngine.readWav(target, srT);
            float[][] g = MasteringEngine.readWav(trigger, srG);
            int fs = srT[0];
            if (fs <= 0) return false;
            int n = Math.min(t[0].length, g[0].length);
            double thresh = Math.pow(10, threshDb / 20.0);
            double a = Math.exp(-1.0 / (Math.max(1, attMs) / 1000.0 * fs));
            double r = Math.exp(-1.0 / (Math.max(10, relMs) / 1000.0 * fs));
            double env = 0;
            for (int i = 0; i < n; i++) {
                double s = (Math.abs(g[0][i]) + (g.length > 1 ? Math.abs(g[1][i]) : 0)) * 0.5;
                /* 峰值包络：上升用 attack，下降用 release（ballistics） */
                env = s > env ? a * env + (1 - a) * s : r * env + (1 - r) * s;
                double gain = 1;
                if (env > thresh) {
                    double duck = thresh / env;              /* 0..1：越超阈值压得越多 */
                    gain = 1 - depth * (1 - duck);
                }
                for (int c = 0; c < t.length; c++) t[c][i] *= gain;
            }
            MasteringEngine.writeWav16(out, t, fs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
