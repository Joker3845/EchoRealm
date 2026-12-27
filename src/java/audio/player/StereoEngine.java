package audio.player;

import java.io.File;

/**
 * M4 立体声增强（3.0 · v3.9）：M/S 声场宽度 + 声像全景 + 单声道兼容检查。
 * 离线 WAV 后处理（复用 MasteringEngine 的 WAV 读写），接入混音台实时混音产物。
 * 纯 Java 实现，不修改 C 内核与 ere 工程。
 */
public class StereoEngine {

    /**
     * 应用声场宽度（0~200%，100=原始）与全景（-100~+100）到 WAV，输出新文件。
     * M/S 变换：L'=M+w·S，R'=M−w·S（M=(L+R)/2，S=(L-R)/2），w=width/100；
     * 全景：右偏衰减左声道，左偏衰减右声道（与混音台声像逻辑一致）。
     */
    public static File process(File in, File out, double widthPct, int pan) throws Exception {
        int[] srA = new int[1];
        float[][] d = MasteringEngine.readWav(in, srA);
        int ch = d.length;
        int n = d[0].length;
        double w = Math.max(0.0, Math.min(2.0, widthPct / 100.0));
        double p = Math.max(-1.0, Math.min(1.0, pan / 100.0));
        float[] L = d[0];
        float[] R = ch > 1 ? d[1] : d[0];
        double k1 = (1 + w) / 2.0, k2 = (1 - w) / 2.0;   /* L'=k1·L+k2·R，R'=k2·L+k1·R */
        double lg = 1 - Math.max(0, p), rg = 1 + Math.min(0, p);
        float[] oL = new float[n], oR = new float[n];
        for (int i = 0; i < n; i++) {
            double l = L[i], r = R[i];
            oL[i] = (float) ((k1 * l + k2 * r) * lg);
            oR[i] = (float) ((k2 * l + k1 * r) * rg);
        }
        float[][] outD = {oL, oR};
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        MasteringEngine.writeWav16(out, outD, srA[0]);
        return out;
    }

    /**
     * 单声道兼容分析：返回 [L/R 相关系数, 下混单声道电平损失 dB]。
     * 相关系数越接近 1 越安全；loss 表示左右声道下混为单声道后的音量损失，
     * loss>3dB（corr<0.5）时说明存在明显相位抵消风险。
     */
    public static double[] analyze(File in) throws Exception {
        int[] srA = new int[1];
        float[][] d = MasteringEngine.readWav(in, srA);
        int ch = d.length;
        int n = d[0].length;
        float[] L = d[0];
        float[] R = ch > 1 ? d[1] : d[0];
        double ll = 0, rr = 0, lr = 0;
        for (int i = 0; i < n; i++) {
            double l = L[i], r = R[i];
            ll += l * l;
            rr += r * r;
            lr += l * r;
        }
        double corr = (ll <= 1e-12 || rr <= 1e-12) ? 1.0 : lr / Math.sqrt(ll * rr);
        corr = Math.max(-1.0, Math.min(1.0, corr));
        double loss = 10.0 * Math.log10((1 + corr) / 2.0 + 1e-12);
        return new double[]{corr, loss};
    }
}
