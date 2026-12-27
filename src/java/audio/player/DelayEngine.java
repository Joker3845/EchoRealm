package audio.player;

import java.io.File;

/**
 * M3 节奏延迟（3.0 · v3.10）：BPM 同步的延迟/回声效果（feedback delay + 干湿混合）。
 * 离线 WAV 后处理（复用 MasteringEngine 的 WAV 读写），接入混音台混音产物，
 * 可与 M4 立体声增强链式叠加。纯 Java 实现，不修改 C 内核与 ere 工程。
 */
public class DelayEngine {

    /**
     * 对 WAV 施加 feedback delay。
     * @param in       源混音 WAV
     * @param out      输出 WAV
     * @param delayMs  延迟时长（毫秒，由 BPM 与时值换算）
     * @param feedback 反馈量 0~0.9（回声重复次数）
     * @param mix      干湿比 0~1（0=纯原声，1=纯回声）
     */
    public static File process(File in, File out, double delayMs, double feedback, double mix) throws Exception {
        int[] srA = new int[1];
        float[][] d = MasteringEngine.readWav(in, srA);
        int sr = srA[0];
        int ch = d.length;
        int n = d[0].length;
        int dSamp = Math.max(1, (int) Math.round(delayMs / 1000.0 * sr));
        double fb = Math.max(0.0, Math.min(0.9, feedback));
        double m = Math.max(0.0, Math.min(1.0, mix));
        double wet = m, dry = 1.0 - m;
        float[][] o = new float[ch][];
        for (int c = 0; c < ch; c++) {
            float[] x = d[c];
            float[] y = new float[n];
            float[] buf = new float[dSamp];           /* 环形延迟缓冲 */
            int w = 0;                                 /* 写指针 */
            for (int i = 0; i < n; i++) {
                float delayed = buf[w];                /* 取延迟输出（w 同时是读指针，读旧值） */
                y[i] = (float) (dry * x[i] + wet * delayed);
                buf[w] = (float) (x[i] + fb * delayed);/* 反馈：把输入+衰减后的回声写回缓冲 */
                w++;
                if (w >= dSamp) w = 0;
            }
            o[c] = y;
        }
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        MasteringEngine.writeWav16(out, o, sr);
        return out;
    }
}
