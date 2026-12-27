package audio.player;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;

/**
 * KTV 评分引擎：原唱参考旋律分析（自相关音高检测）+ 麦克风实时音高采集 + 跟唱评分。
 * 参考旋律按 100ms 一帧存频率（0=静音），与播放时间轴对齐后逐帧比对。
 */
public class KtvEngine {

    public static final int FRAME_MS = 100;

    /** 帧回调：麦克风实时音高（Hz，0=静音）与音量（dB） */
    public interface FrameListener {
        void onFrame(long ms, double pitchHz, double volDb);
    }

    /* ==================== 参考旋律分析 ==================== */

    /**
     * 分析一首 WAV 的旋律音高曲线：返回每 FRAME_MS 一帧的频率（Hz，0=静音）。
     * 16bit 任意声道/采样率；帧窗口内取检测到的音高（能量低或周期不明显判静音）。
     */
    public static double[] analyzeReference(String wavPath, int maxFrames) {
        try {
            javax.sound.sampled.AudioInputStream ais = AudioSystem.getAudioInputStream(new java.io.File(wavPath));
            javax.sound.sampled.AudioFormat fmt = ais.getFormat();
            int sr = (int) fmt.getSampleRate();
            javax.sound.sampled.AudioFormat mono = new javax.sound.sampled.AudioFormat(sr, 16, 1, true, false);
            javax.sound.sampled.AudioInputStream conv = AudioSystem.getAudioInputStream(mono, ais);
            int frameLen = sr * FRAME_MS / 1000;
            float[] win = new float[frameLen];
            int frames = Math.max(1, (int) Math.ceil(conv.getFrameLength() / (double) frameLen));
            if (maxFrames > 0 && frames > maxFrames) frames = maxFrames;
            double[] out = new double[frames];
            byte[] buf = new byte[frameLen * 2];
            for (int f = 0; f < frames; f++) {
                int got = 0;
                while (got < buf.length) {
                    int n = conv.read(buf, got, buf.length - got);
                    if (n <= 0) break;
                    got += n;
                }
                if (got < frameLen * 2 / 4) break;
                for (int i = 0; i < frameLen; i++) {
                    int off = i * 2;
                    win[i] = (off + 1 < got) ? (short) ((buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)) / 32768f : 0;
                }
                out[f] = detectPitch(win, sr);
            }
            conv.close();
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /* ==================== 音高检测（自相关 AMDF 简化 YIN） ==================== */

    /** 检测一段单声道缓冲的音高（Hz）；静音或周期不明显返回 0 */
    public static double detectPitch(float[] buf, int sr) {
        double energy = 0;
        for (float f : buf) energy += f * f;
        double rms = Math.sqrt(energy / buf.length);
        if (rms < 0.008) return 0;
        int minLag = sr / 1500;             /* 上限 1500Hz */
        if (minLag < 6) minLag = 6;
        int maxLag = sr / 80;               /* 下限 80Hz（人声范围，滤掉贝斯/鼓低频干扰） */
        if (maxLag > buf.length - 1) maxLag = buf.length - 1;
        double best = Double.MAX_VALUE;
        int bestLag = -1;
        for (int lag = minLag; lag <= maxLag; lag++) {
            double diff = 0;
            int n = buf.length - lag;
            for (int i = 0; i < n; i += 2) {
                double d = buf[i] - buf[i + lag];
                diff += d * d;
            }
            diff /= (n / 2);
            if (diff < best) { best = diff; bestLag = lag; }
        }
        if (bestLag <= 0) return 0;
        /* 周期清晰度：差分值与能量比，太大说明周期不明显（噪声/打击乐） */
        if (best > energy * 0.55) return 0;
        return (double) sr / bestLag;
    }

    /* ==================== 麦克风实时采集 ==================== */

    private TargetDataLine mic;
    private Thread micThread;
    private volatile boolean running;
    private FrameListener listener;
    private int sr;

    /* ---- 耳机返听 / 麦音量 / 混响（KTV 演唱设置） ---- */
    volatile boolean monitorOn = false;      /* 返听开关：耳机里实时听到自己的声音 */
    volatile double micGain = 1.0;           /* 麦音量（0~2 倍） */
    volatile double reverbMix = 0.15;        /* 混响混合量（0~1），默认低一点更清楚 */
    private SourceDataLine monitorLine;              /* 返听输出线 */
    private short[] reverbDelay;                     /* 混响延迟缓冲 */
    private int reverbIdx;

    /* ---- 演唱录音（KTV 唱完回放）---- */
    private java.io.ByteArrayOutputStream recBuf;    /* PCM 16bit mono 录音缓冲 */
    private volatile boolean recording;              /* 录音中 */
    private static final int MAX_REC_BYTES = 44100 * 2 * 300;   /* 上限 5 分钟，防内存爆 */

    /** 设置耳机返听开关（戴耳机用，外放会啸叫） */
    public void setMonitor(boolean on) { monitorOn = on; }

    /** 设置麦克风音量（0~2，1=原声） */
    public void setMicGain(double g) { micGain = Math.max(0, Math.min(2, g)); }

    /** 设置混响混合量（0~1，0=无混响） */
    public void setReverb(double mix) { reverbMix = Math.max(0, Math.min(1, mix)); }

    /** 开始录演唱（PCM 16bit mono 44100，上限 5 分钟） */
    public void startRecording() {
        recBuf = new java.io.ByteArrayOutputStream();
        recording = true;
    }

    /** 结束录音并取回 PCM 字节（没录过返回 null） */
    public byte[] stopRecording() {
        recording = false;
        if (recBuf == null) return null;
        byte[] d = recBuf.toByteArray();
        recBuf = null;
        return (d.length > 0) ? d : null;
    }

    /** 开启麦克风采集（44100 16bit mono），每 FRAME_MS 回调一帧；同时开返听输出线 */
    public boolean startMic(FrameListener l) {
        stopMic();
        try {
            sr = 44100;
            AudioFormat fmt = new AudioFormat(sr, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                AudioFormat any = new AudioFormat(44100f, 16, 1, true, false);
                info = new DataLine.Info(TargetDataLine.class, any);
            }
            mic = (TargetDataLine) AudioSystem.getLine(info);
            mic.open(fmt, 4096);
            mic.start();
            /* 返听输出线：立体声 44100 16bit，人声左右复制居中，听着更清楚（戴耳机用） */
            try {
                AudioFormat stereo = new AudioFormat(sr, 16, 2, true, false);
                DataLine.Info outInfo = new DataLine.Info(SourceDataLine.class, stereo);
                if (AudioSystem.isLineSupported(outInfo)) {
                    monitorLine = (SourceDataLine) AudioSystem.getLine(outInfo);
                    monitorLine.open(stereo, 16384);   /* 缓冲适中：太大延迟糊、太小会卡 */
                    monitorLine.start();
                }
            } catch (Throwable ignored) { monitorLine = null; }
            reverbDelay = new short[sr * 100 / 1000];   /* 混响延迟 100ms，短延迟更清楚 */
            reverbIdx = 0;
            listener = l;
            running = true;
            micThread = new Thread(this::micLoop, "ktv-mic");
            micThread.setDaemon(true);
            micThread.start();
            return true;
        } catch (Exception e) {
            try { if (mic != null) mic.close(); } catch (Throwable ignored) {}
            mic = null;
            return false;
        }
    }

    public void stopMic() {
        running = false;
        if (micThread != null) {
            try { micThread.join(400); } catch (InterruptedException ignored) {}
            micThread = null;
        }
        if (mic != null) {
            try { mic.stop(); mic.close(); } catch (Throwable ignored) {}
            mic = null;
        }
        if (monitorLine != null) {
            try { monitorLine.stop(); monitorLine.close(); } catch (Throwable ignored) {}
            monitorLine = null;
        }
    }

    private void micLoop() {
        int frameLen = sr * FRAME_MS / 1000;         /* 评分帧样本数（100ms） */
        float[] win = new float[frameLen];
        short[] frameShort = new short[frameLen];    /* 评分帧按样本累积，杜绝字节错位 */
        int sfill = 0;
        /* 返听用 30ms 小块实时流：攒 100ms 再写会一卡一卡的 */
        int chunk = sr * 30 / 1000 * 2;
        byte[] chunkBuf = new byte[chunk];
        long ms = 0;
        while (running) {
            try {
                int got = mic.read(chunkBuf, 0, chunkBuf.length);
                if (got <= 0) continue;
                /* 耳机返听：小块立即写回输出，低延迟（戴耳机用，外放会啸叫） */
                if (monitorOn && monitorLine != null && reverbDelay != null) {
                    byte[] out = new byte[got * 2];   /* mono → 立体声，左右复制 */
                    for (int i = 0; i < got / 2; i++) {
                        int off = i * 2;
                        short s = (short) ((chunkBuf[off] & 0xFF) | ((chunkBuf[off + 1] & 0xFF) << 8));
                        double dry = s * micGain;
                        double wet = reverbDelay[reverbIdx] * reverbMix;
                        double v = dry + wet;
                        if (v > 32767) v = 32767;
                        else if (v < -32768) v = -32768;
                        reverbDelay[reverbIdx] = (short) (dry + wet * 0.30);   /* 反馈衰减小一点，别糊 */
                        reverbIdx = (reverbIdx + 1) % reverbDelay.length;
                        short o = (short) v;
                        byte lo = (byte) (o & 0xFF), hi = (byte) ((o >> 8) & 0xFF);
                        out[off * 2] = lo; out[off * 2 + 1] = hi;
                        out[off * 2 + 2] = lo; out[off * 2 + 3] = hi;
                    }
                    monitorLine.write(out, 0, out.length);
                }
                /* 评分帧累积：按样本对齐，不丢数据（部分读/奇数字节都不错位） */
                int n = got / 2;
                for (int i = 0; i < n; i++) {
                    int off = i * 2;
                    /* 演唱录音：原声直接存 PCM（不经过返听/混响），KTV 唱完可回放 */
                    if (recording && recBuf != null) {
                        recBuf.write(chunkBuf[off]);
                        recBuf.write(chunkBuf[off + 1]);
                        if (recBuf.size() >= MAX_REC_BYTES) { recording = false; }
                    }
                    frameShort[sfill] = (short) ((chunkBuf[off] & 0xFF) | ((chunkBuf[off + 1] & 0xFF) << 8));
                    sfill++;
                    if (sfill >= frameLen) {
                        for (int k = 0; k < frameLen; k++) win[k] = frameShort[k] / 32768f;
                        double energy = 0;
                        for (float f : win) energy += f * f;
                        double rms = Math.sqrt(energy / frameLen);
                        double db = rms <= 0 ? -90 : 20 * Math.log10(rms);
                        double pitch = detectPitch(win, sr);
                        if (listener != null) listener.onFrame(ms, pitch, db);
                        ms += FRAME_MS;
                        sfill = 0;
                    }
                }
            } catch (Throwable ignored) {
                try { Thread.sleep(20); } catch (InterruptedException ignored2) {}
            }
        }
    }

    /* ==================== 评分 ==================== */

    /**
     * 单帧评分：refHz 参考音高（0=参考无音），pitchHz 当前唱的音高（0=没唱），volDb 音量。
     * 返回本帧得分（0..1）：
     *  - 参考有音：唱且音高接近（±1.5 半音）=1；半音差 1.5~3=0.5；更偏=0.1；没唱=0
     *  - 参考无音：乱唱抢唱扣 0.3（返回 -0.3）
     */
    public static double scoreFrame(double refHz, double pitchHz, double volDb) {
        boolean sang = pitchHz > 0 && volDb > -48;
        if (refHz <= 0) return sang ? -0.3 : 0.0;
        if (!sang) return 0.0;
        double semis = 12.0 * Math.log(pitchHz / refHz) / Math.log(2.0);
        double a = Math.abs(semis);
        if (a <= 1.5) return 1.0;
        if (a <= 3.0) return 0.5;
        return 0.1;
    }

    /** 总评分 → 评级（0..100） */
    public static String grade(double percent) {
        if (percent >= 90) return "S";
        if (percent >= 80) return "A";
        if (percent >= 70) return "B";
        if (percent >= 60) return "C";
        return "D";
    }

    /** 参考旋律对齐：取当前毫秒对应的参考音高 */
    public static double refAt(double[] ref, long ms) {
        if (ref == null || ref.length == 0) return 0;
        int idx = (int) (ms / FRAME_MS);
        if (idx < 0) return 0;
        if (idx >= ref.length) return 0;
        return ref[idx];
    }
}
