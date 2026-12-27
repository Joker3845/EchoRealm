package audio.player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Random;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.FloatControl;

/**
 * X5 环境音引擎（3.0 · v3.8）：纯 Java 合成 白噪音 / 雨声 / 篝火，
 * 用独立 Clip 循环播放，可与 C 引擎播放的音乐并行（共享声卡模式）。
 * 音频全内置生成，不依赖任何外部文件；声卡被独占时返回 false 由 UI 提示。
 */
public class AmbienceEngine {

    public static final int NONE = 0, WHITE = 1, RAIN = 2, FIRE = 3;
    public static final String[] NAMES = {"关闭", "白噪音", "雨声", "篝火"};

    private Clip clip;
    private int type = NONE;
    private int volumePercent = 50;

    /** 启动指定环境音并循环播放；t 传 NONE 等价 stop。返回 false=声卡不可用/启动失败 */
    public synchronized boolean start(int t, int volPct) {
        stop();
        if (t < WHITE || t > FIRE) { type = NONE; return true; }
        try {
            volumePercent = Math.max(10, Math.min(100, volPct));
            byte[] wav = synth(t, volumePercent);
            AudioInputStream ais = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav));
            Clip c = AudioSystem.getClip();
            c.open(ais);
            applyGain(c);
            c.loop(Clip.LOOP_CONTINUOUSLY);
            c.start();
            clip = c;
            type = t;
            return true;
        } catch (Exception e) {
            type = NONE;
            clip = null;
            return false;
        }
    }

    public synchronized void stop() {
        if (clip != null) {
            try { clip.stop(); } catch (Exception ignored) {}
            try { clip.close(); } catch (Exception ignored) {}
            clip = null;
        }
        type = NONE;
    }

    public synchronized boolean isOn() { return type != NONE && clip != null; }
    public synchronized int type() { return type; }

    public synchronized void setVolumePercent(int p) {
        volumePercent = Math.max(10, Math.min(100, p));
        if (clip != null && clip.isOpen()) applyGain(clip);
    }

    private void applyGain(Clip c) {
        try {
            FloatControl g = (FloatControl) c.getControl(FloatControl.Type.MASTER_GAIN);
            double v = volumePercent / 100.0;
            g.setValue((float) (20.0 * Math.log10(Math.max(0.001, v))));
        } catch (Exception ignored) {}
    }

    /** 合成 5 秒循环立体声 WAV（44100Hz / 16bit / PCM），白噪音/雨声/篝火三套算法 */
    private static byte[] synth(int t, int volPct) throws Exception {
        int sr = 44100, n = sr * 5;
        short[] L = new short[n], R = new short[n];
        Random rnd = new Random(20261016L);
        double amp = 0.42 * (0.35 + 0.65 * volPct / 100.0);
        switch (t) {
            case WHITE:
                for (int i = 0; i < n; i++) {
                    short v = (short) ((rnd.nextDouble() * 2 - 1) * 32767 * amp);
                    L[i] = v; R[i] = v;
                }
                break;
            case RAIN: {
                double lp = 0;
                for (int i = 0; i < n; i++) {
                    double w = rnd.nextDouble() * 2 - 1;
                    lp += 0.12 * (w - lp);                      /* 一阶低通 → 雨声沙沙 */
                    double v = lp * 3.2 * amp * 32767;
                    if (rnd.nextDouble() < 0.004) v += (rnd.nextDouble() * 2 - 1) * 0.5 * amp * 32767;  /* 偶发水滴 */
                    short s = (short) Math.max(-32767, Math.min(32767, v));
                    L[i] = s; R[i] = (short) (s * 0.94);
                }
                break;
            }
            case FIRE: {
                double crack = 0, lp = 0;
                for (int i = 0; i < n; i++) {
                    if (rnd.nextDouble() < 0.012) crack = (rnd.nextDouble() * 0.8 + 0.2) * amp * 32767;  /* 噼啪脉冲 */
                    crack *= 0.86;                                                                    /* 指数衰减 */
                    double w = (rnd.nextDouble() * 2 - 1) * 0.25 * amp * 32767;                        /* 火焰底噪 */
                    lp += 0.18 * ((w + crack) - lp);                                                 /* 平滑 */
                    short s = (short) Math.max(-32767, Math.min(32767, lp));
                    L[i] = s; R[i] = (short) (s * 0.88);
                }
                break;
            }
            default:
                throw new IllegalArgumentException("unknown ambience type " + t);
        }
        return toWav(L, R, sr);
    }

    private static byte[] toWav(short[] L, short[] R, int sr) throws Exception {
        int n = L.length;
        int dataLen = n * 4;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(dataLen + 44);
        try (DataOutputStream dos = new DataOutputStream(bos)) {
            dos.writeBytes("RIFF");
            dos.writeInt(Integer.reverseBytes(36 + dataLen));
            dos.writeBytes("WAVE");
            dos.writeBytes("fmt ");
            dos.writeInt(Integer.reverseBytes(16));
            dos.writeShort(Short.reverseBytes((short) 1));
            dos.writeShort(Short.reverseBytes((short) 2));
            dos.writeInt(Integer.reverseBytes(sr));
            dos.writeInt(Integer.reverseBytes(sr * 4));
            dos.writeShort(Short.reverseBytes((short) 4));
            dos.writeShort(Short.reverseBytes((short) 16));
            dos.writeBytes("data");
            dos.writeInt(Integer.reverseBytes(dataLen));
            for (int i = 0; i < n; i++) {
                dos.writeShort(Short.reverseBytes(L[i]));
                dos.writeShort(Short.reverseBytes(R[i]));
            }
        }
        return bos.toByteArray();
    }
}
