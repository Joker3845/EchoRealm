package audio.player;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

/**
 * 一键母带引擎（3.0 · D3）：离线 WAV 母带处理，全自研 DSP。
 * 链路：读取 → LUFS 测量(ITU-R BS.1770-4) → 动态压缩(软拐点) → 响度标准化 → 峰值限制。
 * 用于导出前"一键变专业"：让响度对标流媒体（-14 LUFS），动态收紧、峰值不削顶。
 */
public class MasteringEngine {

    /** 母带处理结果 */
    public static class MasterResult {
        public float[][] data;      /* 处理后音频 [ch][n]，16bit 立体声 */
        public int sampleRate;
        public double lufsIn;       /* 处理前 集成响度（LUFS） */
        public double lufsOut;      /* 处理后 集成响度 */
        public double peakIn;       /* 处理前 峰值（dBFS） */
        public double peakOut;      /* 处理后 峰值 */
        public double gainAppliedDb;/* 响度标准化施加的增益（不含压缩内部增益） */
        public float[] specIn;      /* 处理前 平均频谱（64 对数频段，dBFS，4.2 母带升级） */
        public float[] specOut;     /* 处理后 平均频谱 */
    }

    /* ==================== WAV 读取 ==================== */

    /** 读取任意 WAV → 16bit 立体声 float[][]（保持原采样率；单声道复制双声道） */
    public static float[][] readWav(File f, int[] srOut) throws Exception {
        AudioInputStream ais = AudioSystem.getAudioInputStream(f);
        AudioFormat base = ais.getFormat();
        float sr = base.getSampleRate();
        AudioFormat fmt = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, sr, 16, 2,
                4, sr, false);
        AudioInputStream conv = AudioSystem.getAudioInputStream(fmt, ais);
        int bytesPerFrame = fmt.getFrameSize();
        long frameLen = ais.getFrameLength();
        byte[] all;
        if (frameLen > 0) {
            int n = (int) Math.min(frameLen * bytesPerFrame, Integer.MAX_VALUE - 8L);
            all = new byte[n];
            int off = 0;
            while (off < all.length) {
                int r = conv.read(all, off, all.length - off);
                if (r <= 0) break;
                off += r;
            }
        } else {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int r;
            while ((r = conv.read(buf)) > 0) bos.write(buf, 0, r);
            all = bos.toByteArray();
        }
        int frames = all.length / bytesPerFrame;
        float[][] out = decode(all, frames, fmt);
        ais.close();
        conv.close();
        if (srOut != null && srOut.length > 0) srOut[0] = (int) Math.round(sr);
        return out;
    }

    private static float[][] decode(byte[] all, int frames, AudioFormat fmt) {
        int ch = fmt.getChannels();
        int bits = fmt.getSampleSizeInBits();
        int bytesPer = bits / 8;
        float[][] out = new float[2][frames];
        boolean big = fmt.isBigEndian();
        for (int i = 0; i < frames; i++) {
            for (int c = 0; c < Math.min(ch, 2); c++) {
                int idx = i * fmt.getFrameSize() + c * bytesPer;
                double v;
                if (bits == 16) {
                    int s = (all[idx] & 0xFF) | ((all[idx + 1] & 0xFF) << 8);
                    if (big) s = ((all[idx] & 0xFF) << 8) | (all[idx + 1] & 0xFF);
                    short ss = (short) s;
                    v = ss / 32768.0;
                } else if (bits == 24) {
                    int x = (all[idx] & 0xFF) | ((all[idx + 1] & 0xFF) << 8) | ((all[idx + 2] & 0xFF) << 16);
                    v = x / 8388608.0;
                } else {
                    int x = (all[idx] & 0xFF) | ((all[idx + 1] & 0xFF) << 8) | ((all[idx + 2] & 0xFF) << 16) | ((all[idx + 3] & 0xFF) << 24);
                    v = x / 2147483648.0;
                }
                out[c][i] = (float) v;
            }
        }
        if (ch == 1) {
            for (int i = 0; i < frames; i++) out[1][i] = out[0][i];
        }
        return out;
    }

    /* ==================== ITU-R BS.1770-4 集成响度 ==================== */

    /** K-weighting 双二阶（RBJ 音频 EQ 系数） */
    static class Biquad {
        double b0, b1, b2, a1, a2;
        double x1, x2, y1, y2;
        double process(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
        void reset() { x1 = x2 = y1 = y2 = 0; }
    }

    static Biquad highShelf(int sr, double f0, double q, double dbGain) {
        Biquad f = new Biquad();
        double A = Math.pow(10, dbGain / 40.0);
        double w0 = 2 * Math.PI * f0 / sr;
        double cosw = Math.cos(w0), sinw = Math.sin(w0);
        double alpha = sinw / 2 * Math.sqrt((A + 1 / A) * (1 / 1.0 - 1) + 2);
        double t = 2 * Math.sqrt(A) * alpha;
        f.b0 = A * ((A + 1) + (A - 1) * cosw + t);
        f.b1 = -2 * A * ((A - 1) + (A + 1) * cosw);
        f.b2 = A * ((A + 1) + (A - 1) * cosw - t);
        double a0 = (A + 1) - (A - 1) * cosw + t;
        f.a1 = 2 * ((A - 1) - (A + 1) * cosw);
        f.a2 = (A + 1) - (A - 1) * cosw - t;
        f.b0 /= a0; f.b1 /= a0; f.b2 /= a0; f.a1 /= a0; f.a2 /= a0;
        return f;
    }

    static Biquad highPass(int sr, double f0, double q) {
        Biquad f = new Biquad();
        double w0 = 2 * Math.PI * f0 / sr;
        double cosw = Math.cos(w0);
        double alpha = Math.sin(w0) / (2 * q);
        f.b0 = (1 + cosw) / 2; f.b1 = -(1 + cosw); f.b2 = (1 + cosw) / 2;
        double a0 = 1 + alpha;
        f.a1 = -2 * cosw; f.a2 = 1 - alpha;
        f.b0 /= a0; f.b1 /= a0; f.b2 /= a0; f.a1 /= a0; f.a2 /= a0;
        return f;
    }

    /** 测量立体声宽度：side/mid 能量比（0=纯单声道，越大声场越宽；流行歌一般 0.1~0.5） */
    public static double measureWidth(float[][] data) {
        if (data.length < 2) return 0.0;
        int n = data[0].length;
        float[] l = data[0], r = data[1];
        double midE = 0, sideE = 0;
        for (int i = 0; i < n; i++) {
            double m = (l[i] + r[i]) * 0.5;
            double s = (l[i] - r[i]) * 0.5;
            midE += m * m;
            sideE += s * s;
        }
        return Math.sqrt(sideE / (midE + 1e-12));
    }

    /* ============ 4.2 母带升级：Linkwitz-Riley 4阶分频（LR4，-24dB/oct） ============ */
    /* 低频≤150Hz / 中频150~4kHz / 高频≥4kHz；交叉点两路各 -6dB 相加平坦，重建无损 */

    /** 二阶 Butterworth 低通（Q=0.7071，LR4 的单级） */
    static Biquad lowPass2(int sr, double f0) {
        Biquad f = new Biquad();
        double w0 = 2 * Math.PI * f0 / sr;
        double cosw = Math.cos(w0);
        double alpha = Math.sin(w0) / Math.sqrt(2.0);
        f.b0 = (1 - cosw) / 2; f.b1 = 1 - cosw; f.b2 = (1 - cosw) / 2;
        double a0 = 1 + alpha;
        f.a1 = -2 * cosw; f.a2 = 1 - alpha;
        f.b0 /= a0; f.b1 /= a0; f.b2 /= a0; f.a1 /= a0; f.a2 /= a0;
        return f;
    }

    /** 二阶 Butterworth 高通（Q=0.7071，LR4 的单级） */
    static Biquad highPass2(int sr, double f0) {
        Biquad f = new Biquad();
        double w0 = 2 * Math.PI * f0 / sr;
        double cosw = Math.cos(w0);
        double alpha = Math.sin(w0) / Math.sqrt(2.0);
        f.b0 = (1 + cosw) / 2; f.b1 = -(1 + cosw); f.b2 = (1 + cosw) / 2;
        double a0 = 1 + alpha;
        f.a1 = -2 * cosw; f.a2 = 1 - alpha;
        f.b0 /= a0; f.b1 /= a0; f.b2 /= a0; f.a1 /= a0; f.a2 /= a0;
        return f;
    }

    /** 级联两阶 = LR4；返回整段滤波结果（逐采样顺序处理） */
    static float[] lrFilter(float[] x, Biquad s1, Biquad s2) {
        int n = x.length;
        float[] y = new float[n];
        double[] tmp = new double[n];
        s1.reset();
        for (int i = 0; i < n; i++) tmp[i] = s1.process(x[i]);
        s2.reset();
        for (int i = 0; i < n; i++) y[i] = (float) s2.process(tmp[i]);
        return y;
    }

    /** LR4 三频段分频：low = 低通(150Hz)，high = 高通(4kHz)，mid = 全通 - low - high */
    static float[][] split3(float[] x, int sr) {
        float[] low = lrFilter(x, lowPass2(sr, 150.0), lowPass2(sr, 150.0));
        float[] high = lrFilter(x, highPass2(sr, 4000.0), highPass2(sr, 4000.0));
        int n = x.length;
        float[] mid = new float[n];
        for (int i = 0; i < n; i++) mid[i] = x[i] - low[i] - high[i];
        return new float[][]{low, mid, high};
    }

    /** 三频段多段压缩：低音慢包络保节奏，中频温和保人声，高频快包络收毛刺；压缩后相加重建 */
    static float[] multibandCompress(float[] x, int sr, double thLow, double ratioLow,
                                     double thMid, double ratioMid,
                                     double thHigh, double ratioHigh) {
        float[][] bands = split3(x, sr);
        float[] low = compress(bands[0], sr, thLow, ratioLow, 30, 250);   /* 低：attack 30ms / release 250ms */
        float[] mid = compress(bands[1], sr, thMid, ratioMid, 10, 120);   /* 中：attack 10ms / release 120ms */
        float[] high = compress(bands[2], sr, thHigh, ratioHigh, 5, 80);  /* 高：attack 5ms / release 80ms */
        int n = x.length;
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            double v = low[i] + mid[i] + high[i];
            y[i] = (float) (v > 1.0 ? 1.0 : v < -1.0 ? -1.0 : v);   /* 瞬时软削波保护（极少触发） */
        }
        return y;
    }

    /* ============ 4.2 母带升级：mid/side 立体声增强 ============ */
    /** mid = (L+R)/2，side = (L-R)/2；side×width 再解码。width=1.0 不变，>1 声场变宽，<1 收窄 */
    static float[][] stereoWiden(float[][] d, double width) {
        if (d.length < 2 || Math.abs(width - 1.0) < 1e-6) return d;
        int n = d[0].length;
        float[] l = d[0], r = d[1];
        for (int i = 0; i < n; i++) {
            double m = (l[i] + r[i]) * 0.5;
            double s = (l[i] - r[i]) * 0.5 * width;
            l[i] = (float) (m + s);
            r[i] = (float) (m - s);
        }
        return d;
    }

    /* ============ 4.2 母带升级：FFT 平均频谱（对数频段，用于频谱对比图） ============ */

    /** 迭代 radix-2 FFT（就地，re/im） */
    static void fft(float[] re, float[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            float wr = (float) Math.cos(ang), wi = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int idx = i + k + len / 2;
                    float tr = re[idx] * cr - im[idx] * ci;
                    float ti = re[idx] * ci + im[idx] * cr;
                    re[idx] = re[i + k] - tr;
                    im[idx] = im[i + k] - ti;
                    re[i + k] += tr;
                    im[i + k] += ti;
                    float ncr = cr * wr - ci * wi;
                    float nci = cr * wi + ci * wr;
                    cr = ncr; ci = nci;
                }
            }
        }
    }

    /** 全曲平均频谱 → 64 对数频段（20Hz~20kHz），返回 dBFS；左声道采样（立体声对称足够画图） */
    public static float[] averageSpectrum(float[][] data, int sr) {
        int bins = 64;
        double fMin = 20.0, fMax = 20000.0;
        int ch = data.length;
        int total = data[0].length;
        int n = 4096;
        while (n > total / 4 && n > 256) n >>= 1;
        double[] acc = new double[bins];
        int[] cnt = new int[bins];
        float[] hann = new float[n];
        for (int i = 0; i < n; i++) hann[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
        int hop = n / 2;
        float[] re = new float[n], im = new float[n];
        int frames = 0;
        for (int start = 0; start + n <= total; start += hop) {
            for (int i = 0; i < n; i++) {
                double v = 0;
                for (int c = 0; c < ch; c++) v += data[c][start + i];
                re[i] = (float) (v / ch * hann[i]);
                im[i] = 0;
            }
            fft(re, im);
            for (int k = 1; k <= n / 2; k++) {
                double f = (double) k * sr / n;
                if (f < fMin || f > fMax) continue;
                double r = (Math.log(f / fMin) / Math.log(fMax / fMin)) * (bins - 1);
                int b = (int) Math.round(r);
                if (b < 0) b = 0; if (b >= bins) b = bins - 1;
                acc[b] += re[k] * re[k] + im[k] * im[k];
                cnt[b]++;
            }
            frames++;
            if (frames >= 800) break;   /* 最多 800 帧 ≈ 采样 1~2 分钟，足够统计平均 */
        }
        float[] out = new float[bins];
        for (int b = 0; b < bins; b++) {
            out[b] = cnt[b] > 0 ? (float) (10 * Math.log10(acc[b] / cnt[b] + 1e-12)) : -120f;
        }
        return out;
    }

    /** BS.1770-4 集成响度（K-weighting + 400ms 块 75% 重叠 + 算术平均） */
    public static double measureLUFS(float[][] data, int sr) {
        int ch = data.length;
        int n = data[0].length;
        if (n == 0) return -70;
        Biquad shelf = highShelf(sr, 1681.0, 0.707, 4.0);
        Biquad hp = highPass(sr, 38.0, 0.71);
        float[][] w = new float[ch][n];
        for (int c = 0; c < ch; c++) {
            shelf.reset(); hp.reset();
            for (int i = 0; i < n; i++) w[c][i] = (float) hp.process(shelf.process(data[c][i]));
        }
        int hop = sr / 10;              /* 100ms */
        int win = sr * 2 / 5;           /* 400ms */
        if (win < 1) win = 1;
        double[] g = new double[]{1.0, 1.0, 1.0, 1.0, 1.41, 1.41};
        double sum = 0;
        int blocks = 0;
        for (int start = 0; start + win <= n; start += hop) {
            double z = 0;
            for (int c = 0; c < ch; c++) {
                double e = 0;
                for (int i = start; i < start + win; i++) e += w[c][i] * w[c][i];
                z += (c < g.length ? g[c] : 1.0) * e / win;
            }
            sum += -0.691 + 10 * Math.log10(z + 1e-12);
            blocks++;
        }
        return blocks > 0 ? sum / blocks : -70;
    }

    /* ==================== 动态压缩（软拐点，采样级包络） ==================== */

    static float[] compress(float[] x, int sr, double thresholdDb, double ratio,
                            double attackMs, double releaseMs) {
        int n = x.length;
        float[] y = new float[n];
        double atk = Math.exp(-1.0 / Math.max(1, sr * attackMs / 1000.0));
        double rel = Math.exp(-1.0 / Math.max(1, sr * releaseMs / 1000.0));
        double th = Math.pow(10, thresholdDb / 20.0);
        double th2 = Math.pow(10, (thresholdDb + 8) / 20.0);   /* 软拐点结束（8dB 过渡） */
        double slope = 1 - 1 / ratio;
        double env = 0;
        for (int i = 0; i < n; i++) {
            double absv = Math.abs(x[i]);
            env = (absv > env) ? (atk * env + (1 - atk) * absv)
                               : (rel * env + (1 - rel) * absv);
            double g = 1;
            if (env > th && th2 > th) {
                if (env <= th2) {
                    double over = (env - th) / (th2 - th);
                    g = Math.pow(env / th, -over * slope);
                } else {
                    g = Math.pow(env / th, -slope);
                }
            }
            y[i] = (float) (x[i] * g);
        }
        return y;
    }

    static double peakDb(float[][] d) {
        double pk = 0;
        for (float[] c : d) for (float v : c) pk = Math.max(pk, Math.abs(v));
        return 20 * Math.log10(pk + 1e-12);
    }

    static void applyGain(float[][] d, double db) {
        double g = Math.pow(10, db / 20.0);
        for (float[] c : d) for (int i = 0; i < c.length; i++) c[i] *= g;
    }

    /** 软限制器：只压超过峰值的瞬时采样（超量保留 5%），不牺牲整体响度 */
    static float[] limit(float[] x, double ceilingDb) {
        int n = x.length;
        float[] y = new float[n];
        double ceil = Math.pow(10, ceilingDb / 20.0);
        for (int i = 0; i < n; i++) {
            double a = Math.abs(x[i]);
            if (a > ceil) {
                double over = (a - ceil) * 0.05;
                y[i] = (float) (Math.signum(x[i]) * (ceil + over));
            } else {
                y[i] = x[i];
            }
        }
        return y;
    }

    /* ==================== 母带主流程 ==================== */

    /**
     * 一键母带 v4.2：多段压缩(可选) → 立体声增强(可选) → 响度标准化 → 峰值限制。
     * @param in           源 WAV
     * @param targetLufs   目标响度（如 -14）
     * @param peakCeilDb   峰值上限（如 -1.5）
     * @param ratio        压缩比率（2~8:1，多段模式作中频基准）
     * @param thresholdDb  压缩阈值（-30~-8，多段模式作中频基准）
     * @param width        mid/side 声场宽度（1.0=不变，>1 变宽，0.5~1.8）
     * @param multiband    是否启用三频段多段压缩（false = 旧单段压缩）
     */
    public static MasterResult master(File in, double targetLufs, double peakCeilDb,
                                      double ratio, double thresholdDb,
                                      double width, boolean multiband) throws Exception {
        int[] srA = new int[1];
        float[][] data = readWav(in, srA);
        int sr = srA[0];
        MasterResult r = new MasterResult();
        r.sampleRate = sr;
        r.lufsIn = measureLUFS(data, sr);
        r.peakIn = peakDb(data);
        r.specIn = averageSpectrum(data, sr);
        /* 1. 动态压缩（每通道）：多段或单段 */
        int ch = data.length;
        float[][] c = new float[ch][];
        for (int i = 0; i < ch; i++) {
            if (multiband) {
                /* 三频段参数由用户档位（ratio/thresholdDb）缩放：低音 +3dB 阈值保节奏、高频 -4dB 阈值收毛刺 */
                c[i] = multibandCompress(data[i], sr,
                        thresholdDb + 3, Math.max(1.5, ratio * 0.8),
                        thresholdDb, ratio,
                        thresholdDb - 4, Math.min(6.0, ratio * 1.4));
            } else {
                c[i] = compress(data[i], sr, thresholdDb, ratio, 10, 150);
            }
        }
        /* 2. mid/side 立体声增强（在压缩后、响度标准化前） */
        if (Math.abs(width - 1.0) > 1e-6) c = stereoWiden(c, width);
        /* 3. 响度标准化到目标 */
        double cur = measureLUFS(c, sr);
        double gainDb = targetLufs - cur;
        applyGain(c, gainDb);
        /* 4. 软限制器压瞬时超限（不牺牲整体响度） */
        for (int i = 0; i < ch; i++) c[i] = limit(c[i], peakCeilDb);
        double pk = peakDb(c);
        if (pk > peakCeilDb) applyGain(c, peakCeilDb - pk);   /* 极端情况校准（极少触发） */
        /* 5. 限制器损失响度后，补一次标准化回目标（只补增益，再软限一次） */
        double cur2 = measureLUFS(c, sr);
        if (cur2 < targetLufs - 0.5) {
            applyGain(c, targetLufs - cur2);
            for (int i = 0; i < ch; i++) c[i] = limit(c[i], peakCeilDb);
        }
        r.data = c;
        r.lufsOut = measureLUFS(c, sr);
        r.peakOut = peakDb(c);
        r.gainAppliedDb = gainDb;
        r.specOut = averageSpectrum(c, sr);
        return r;
    }

    /* ==================== WAV 写出 ==================== */

    /** 写 16bit PCM WAV（保持声道数与采样率） */
    public static void writeWav16(File f, float[][] data, int sr) throws Exception {
        int ch = data.length;
        int n = data[0].length;
        int block = ch * 2;
        int dataLen = n * block;
        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(f)))) {
            dos.writeBytes("RIFF");
            dos.writeInt(Integer.reverseBytes(36 + dataLen));
            dos.writeBytes("WAVE");
            dos.writeBytes("fmt ");
            dos.writeInt(Integer.reverseBytes(16));
            dos.writeShort(Short.reverseBytes((short) 1));
            dos.writeShort(Short.reverseBytes((short) ch));
            dos.writeInt(Integer.reverseBytes(sr));
            dos.writeInt(Integer.reverseBytes(sr * block));
            dos.writeShort(Short.reverseBytes((short) block));
            dos.writeShort(Short.reverseBytes((short) 16));
            dos.writeBytes("data");
            dos.writeInt(Integer.reverseBytes(dataLen));
            byte[] buf = new byte[65536];
            int fill = 0;
            for (int i = 0; i < n; i++) {
                for (int c = 0; c < ch; c++) {
                    short s = (short) (Math.max(-1, Math.min(1, data[c][i])) * 32767);
                    buf[fill++] = (byte) (s & 0xFF);
                    buf[fill++] = (byte) ((s >> 8) & 0xFF);
                    if (fill >= buf.length - 4) {
                        dos.write(buf, 0, fill);
                        fill = 0;
                    }
                }
            }
            if (fill > 0) dos.write(buf, 0, fill);
        }
    }
}
