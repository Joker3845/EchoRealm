package audio.player;

import java.io.File;

/**
 * M2 智能降噪（3.0 · 攒批期内）：噪声门 + 智能去噪（底噪消除）。
 * 离线 WAV 后处理（复用 MasteringEngine 的 WAV 读写），接入混音台混音产物，
 * 链顺序：智能降噪 → 压缩器 → 节奏延迟 → 立体声增强。纯 Java 实现，不改 C 内核与 ere 工程。
 *
 * 两种模式：
 *  - 噪声门（mode=0）：包络低于阈值按展开比衰减（Floor 控制衰减深度），attack/release 平滑防爆音；
 *  - 智能去噪（mode=1）：自动在整段中定位能量最低的连续片段估计噪声谱，
 *    分帧 STFT 做谱减法（谱减强度由 depth 控制），保留原相位，ISTFT 重叠相加重建。
 */
public class NoiseReduceEngine {

    public static class Result {
        public double inPeakDb = -60.0;
        public double outPeakDb = -60.0;
    }

    public static Result process(File in, File out, int mode, double thresholdDb, double depth) throws Exception {
        int[] srA = new int[1];
        float[][] d = MasteringEngine.readWav(in, srA);
        int sr = srA[0];
        int ch = d.length;
        int n = d[0].length;
        double inPeak = 0.0, outPeak = 0.0;
        float[][] o = new float[ch][];
        for (int c = 0; c < ch; c++) {
            float[] x = d[c];
            for (int i = 0; i < n; i++) if (Math.abs(x[i]) > inPeak) inPeak = x[i];
            float[] y = (mode == 0) ? gate(x, sr, thresholdDb, depth)
                                    : spectralSubtract(x, sr, thresholdDb, depth);
            for (int i = 0; i < n; i++) if (Math.abs(y[i]) > outPeak) outPeak = y[i];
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

    /** 噪声门：包络跟随（同压缩器），低于阈值按展开比衰减到 Floor */
    private static float[] gate(float[] x, int sr, double thresholdDb, double depth) {
        int n = x.length;
        double th = Math.pow(10.0, thresholdDb / 20.0);
        /* depth 0-100 → Floor 0~-60dB 展开比（低于阈值每 1dB 输入衰减 floorDb/（阈值-地板）dB） */
        double floorDb = -(6.0 + depth / 100.0 * 54.0);
        double floorLin = Math.pow(10.0, floorDb / 20.0);
        double attCoeff = Math.exp(-1.0 / (0.005 * sr));    /* attack 5ms */
        double relCoeff = Math.exp(-1.0 / (0.15 * sr));     /* release 150ms */
        double env = 0.0;
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            double abs = Math.abs(x[i]);
            double coeff = (abs > env) ? attCoeff : relCoeff;
            env += (abs - env) * (1.0 - coeff);
            double gain = 1.0;
            if (env < th) {
                /* 线性内插到 floor：env=th 时 gain=1，env→0 时 gain→floorLin */
                gain = 1.0 - (1.0 - floorLin) * (1.0 - Math.min(1.0, env / th));
            }
            y[i] = (float) (x[i] * gain);
        }
        return y;
    }

    /** 智能去噪：自动估计噪声谱 + STFT 谱减（Radix-2 FFT/ISTFT，2048 帧、512 hop、Hann 窗） */
    private static float[] spectralSubtract(float[] x, int sr, double thresholdDb, double depth) {
        int n = x.length;
        final int N = 2048, hop = 512;
        double alpha = 1.0 + depth / 100.0 * 3.0;     /* 谱减强度 1.0~4.0 */
        double beta = 0.02;                            /* 频谱底限防音乐染色 */
        double[] win = hann(N);
        /* 1) 噪声谱估计：分帧算能量，取能量最低的连续 30 帧（约 0.34s）平均 */
        int frameCount = Math.max(1, (n - N) / hop + 1);
        double[] frameE = new double[frameCount];
        for (int f = 0; f < frameCount; f++) {
            double e = 0;
            int base = f * hop;
            for (int k = 0; k < N; k++) {
                int idx = base + k;
                if (idx < n) e += x[idx] * x[idx];
            }
            frameE[f] = e;
        }
        int estLen = Math.min(30, frameCount);
        int estStart = 0;
        double best = Double.MAX_VALUE;
        for (int f = 0; f + estLen <= frameCount; f++) {
            double s = 0;
            for (int j = f; j < f + estLen; j++) s += frameE[j];
            if (s < best) { best = s; estStart = f; }
        }
        double[] noiseMag = new double[N / 2 + 1];
        int nEst = 0;
        for (int f = estStart; f < estStart + estLen; f++) {
            double[] re = new double[N], im = new double[N];
            int base = f * hop;
            for (int k = 0; k < N; k++) {
                int idx = base + k;
                if (idx < n) re[k] = x[idx] * win[k];
            }
            fft(re, im);
            for (int b = 0; b <= N / 2; b++) noiseMag[b] += Math.hypot(re[b], im[b]);
            nEst++;
        }
        if (nEst > 0) for (int b = 0; b <= N / 2; b++) noiseMag[b] /= nEst;
        /* 阈值微调：低于阈值 dB 的频点噪声谱按比例缩放（灵敏度） */
        double sens = Math.pow(10.0, thresholdDb / 20.0);   /* -55dB ≈ 0.0018 */
        for (int b = 0; b <= N / 2; b++) noiseMag[b] *= (0.5 + 0.5 * Math.min(1.0, sens * 1000.0));
        /* 2) 谱减主循环 */
        double[] acc = new double[n];
        double[] wsum = new double[n];
        for (int f = 0; f < frameCount; f++) {
            int base = f * hop;
            double[] re = new double[N], im = new double[N];
            for (int k = 0; k < N; k++) {
                int idx = base + k;
                if (idx < n) re[k] = x[idx] * win[k];
            }
            fft(re, im);
            for (int b = 0; b <= N / 2; b++) {
                double mag = Math.hypot(re[b], im[b]);
                double phase = Math.atan2(im[b], re[b]);
                double sub = alpha * noiseMag[b];
                double m2 = Math.max(mag - sub, beta * mag);
                re[b] = m2 * Math.cos(phase);
                im[b] = m2 * Math.sin(phase);
            }
            for (int b = N / 2 + 1; b < N; b++) {   /* 共轭对称重建 */
                re[b] = re[N - b];
                im[b] = -im[N - b];
            }
            ifft(re, im);
            for (int k = 0; k < N; k++) {
                int idx = base + k;
                if (idx < n) { acc[idx] += re[k] * win[k]; wsum[idx] += win[k] * win[k]; }
            }
        }
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            double s = (wsum[i] > 1e-6) ? acc[i] / wsum[i] : 0.0;   /* WOLA 归一化 */
            y[i] = (float) s;
        }
        return y;
    }

    private static double[] hann(int n) {
        double[] w = new double[n];
        for (int i = 0; i < n; i++) w[i] = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (n - 1));
        return w;
    }

    /** Radix-2 正变换（原地，re/im 长度须为 2 的幂） */
    private static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wRe = Math.cos(ang), wIm = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cRe = 1.0, cIm = 0.0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    double uRe = re[a], uIm = im[a];
                    double vRe = re[b] * cRe - im[b] * cIm;
                    double vIm = re[b] * cIm + im[b] * cRe;
                    re[a] = uRe + vRe; im[a] = uIm + vIm;
                    re[b] = uRe - vRe; im[b] = uIm - vIm;
                    double nRe = cRe * wRe - cIm * wIm;
                    cIm = cRe * wIm + cIm * wRe;
                    cRe = nRe;
                }
            }
        }
    }

    /** 逆变换：共轭 → 正变换 → 共轭 → 缩放 1/N */
    private static void ifft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 0; i < n; i++) im[i] = -im[i];
        fft(re, im);
        for (int i = 0; i < n; i++) { re[i] /= n; im[i] = -im[i] / n; }
    }

    private static double toDb(double v) {
        return v <= 0.0 ? -60.0 : 20.0 * Math.log10(Math.abs(v));
    }
}
