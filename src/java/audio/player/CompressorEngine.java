package audio.player;

import java.io.File;

/**
 * M1 压缩器（3.0 · 攒批期内）：动态范围压缩器（阈值/比率/Attack/Release/补偿增益）。
 * 离线 WAV 后处理（复用 MasteringEngine 的 WAV 读写），接入混音台混音产物，
 * 链顺序：压缩器 → 节奏延迟 → 立体声增强。纯 Java 实现，不改 C 内核与 ere 工程。
 */
public class CompressorEngine {

    /** 处理结果统计（供 UI 电平表显示） */
    public static class Result {
        public double inPeakDb = -60.0;    /* 输入峰值 dBFS */
        public double outPeakDb = -60.0;   /* 输出峰值 dBFS */
    }

    /**
     * 对 WAV 施加动态压缩。
     * @param in         源混音 WAV
     * @param out        输出 WAV
     * @param threshold  阈值（dBFS，-60~0）
     * @param ratio      压缩比率（1.0~8.0，1.0=旁通）
     * @param attackMs   Attack 时间（毫秒）
     * @param releaseMs  Release 时间（毫秒）
     * @param makeupDb   补偿增益（dB，-6~+12）
     * @return 输入/输出峰值统计（电平表用）
     */
    public static Result process(File in, File out, double threshold, double ratio,
                                 double attackMs, double releaseMs, double makeupDb) throws Exception {
        int[] srA = new int[1];
        float[][] d = MasteringEngine.readWav(in, srA);
        int sr = srA[0];
        int ch = d.length;
        int n = d[0].length;
        double att = Math.max(0.001, attackMs / 1000.0);      /* 秒 */
        double rel = Math.max(0.01, releaseMs / 1000.0);
        double attCoeff = Math.exp(-1.0 / (att * sr));        /* 攻击：小时间常数 → 快速跟随 */
        double relCoeff = Math.exp(-1.0 / (rel * sr));        /* 释放：大时间常数 → 缓慢回落 */
        double th = Math.pow(10.0, threshold / 20.0);         /* 线性阈值 */
        double slope = 1.0 - 1.0 / Math.max(1.0, ratio);      /* 超出量压缩斜率 */
        double makeup = Math.pow(10.0, makeupDb / 20.0);
        double env = 0.0;
        double inPeak = 0.0, outPeak = 0.0;
        float[][] o = new float[ch][];
        for (int c = 0; c < ch; c++) {
            float[] x = d[c];
            float[] y = new float[n];
            for (int i = 0; i < n; i++) {
                double abs = Math.abs(x[i]);
                if (abs > inPeak) inPeak = abs;
                /* 包络跟随（用第 0 声道统一检测，其余声道复用，避免左右不一致） */
                double target = (c == 0) ? abs : Math.abs(d[0][i]);
                double coeff = (target > env) ? attCoeff : relCoeff;
                env += (target - env) * (1.0 - coeff);
                double gain = 1.0;
                if (env > th && ratio > 1.01) {
                    gain = Math.pow(th / env, slope);         /* 超出阈值部分按斜率衰减 */
                }
                double v = x[i] * gain * makeup;
                if (Math.abs(v) > outPeak) outPeak = v;
                y[i] = (float) v;
            }
            o[c] = y;
        }
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        MasteringEngine.writeWav16(out, o, sr);
        Result r = new Result();
        r.inPeakDb = toDb(inPeak);
        r.outPeakDb = toDb(outPeak);
        return r;
    }

    private static double toDb(double v) {
        return v <= 0.0 ? -60.0 : 20.0 * Math.log10(v);
    }
}
