package audio.player;

import java.io.File;

/**
 * AudioEngine — Java 与 C 音频内核之间的 JNI 桥。
 * native 方法由 audio_engine.dll（C 语言编写，源码见 src\c\audio_engine.c）实现。
 */
public class AudioEngine {

    /** C 引擎是否加载成功 */
    public static final boolean AVAILABLE;

    static {
        boolean ok = false;
        try {
            File dll = new File(System.getProperty("user.dir"), "audio_engine.dll");
            /* 运行目录没有则找 jar 所在目录 */
            if (!dll.exists()) {
                try {
                    java.net.URI uri = AudioEngine.class.getProtectionDomain()
                            .getCodeSource().getLocation().toURI();
                    File f = new File(uri);
                    if (f.isFile()) f = f.getParentFile();
                    if (f != null) dll = new File(f, "audio_engine.dll");
                } catch (Exception ignored) {}
            }
            /* 开发态兜底：user.dir 已被改成用户数据目录（4.1 起），按 AppPaths 找到程序目录再找一次 */
            if (!dll.exists()) {
                try { dll = new File(AppPaths.APP_DIR, "audio_engine.dll"); } catch (Throwable ignored) {}
            }
            if (dll.exists()) {
                System.load(dll.getAbsolutePath());
                ok = true;
            }
        } catch (Throwable t) {
            System.err.println("C 音频引擎加载失败: " + t.getMessage());
        }
        AVAILABLE = ok;
    }

    /** 播放 WAV 文件。返回 0 成功，负数为错误码。 */
    public static native int play(String path);

    /** 停止播放 */
    public static native int stop();

    /** 暂停 */
    public static native int pause();

    /** 继续 */
    public static native int resume();

    /** 设置音量 0-100 */
    public static native void setVolume(int volume);

    /** 设置均衡器某段增益：band 0-9（31.5/63/125/250/500/1k/2k/4k/8k/16k Hz），gain -12 ~ +12 dB（2.0 十段专业 EQ） */
    public static native void setEQ(int band, int gainDb);

    /** 音效模式：0=关闭 2=环绕（mid/side 声场展宽） 4=人声增强 5=混响 6=杜比环绕 7=去伴奏 */
    public static native void setEffect(int mode);

    /** 4.1.4 专业混响台：on 开关，mode 0房间1大厅2板式3弹簧4教堂，wet 0~1 干湿比，preMs 预延迟毫秒，
     *  decaySec 衰减秒，damp 0~1 高频阻尼 */
    public static native void setReverb(int on, int mode, double wet, double preMs, double decaySec, double damp);

    /** 声道平衡：-100 全左 ~ 0 居中 ~ +100 全右 */
    public static native void setBalance(int balance);

    /** 实时变调：semitones -12 ~ +12 半音。0=不变。v1 磁带式（时长随变）。 */
    public static native void setPitch(int semitones);

    /** HiFi bit-perfect 直通：1=跳过 EQ/混响/音效源码直出，0=正常管线 */
    public static native void setBitPerfect(int on);

    /** 臻境超解析（DSP 音质档）：1=开启高频重建（谐波激励）+ 瞬态恢复，0=关闭 */
    public static native void setSuperRes(int on);

    /** 当前输出链路位深：24 / 16 / 32（float 引擎），未播放时返回 16 */
    public static native int getOutputBits();

    /** 实时母带总线：0=关 1=轻 2=中 3=强（三路分频压缩 + 声场加宽 + 软限幅，作为输出前最后一级） */
    public static native void setRealtimeMaster(int level);

    /** 跳转到指定毫秒位置 */
    public static native int seek(long ms);

    /** 播放状态：0 停止 1 播放中 2 暂停 */
    public static native int getState();

    /** 当前播放位置（毫秒） */
    public static native long getPosition();

    /** 当前曲目总时长（毫秒） */
    public static native long getDuration();

    /** 实时频谱：返回 bands 个频段能量（0.0~1.0），未播放时全 0 */
    public static native float[] getSpectrum(int bands);

    /** 实时频谱（零分配版）：把 bands 个能量填进调用方预分配的 out 数组，不新建数组 */
    public static native void getSpectrumInto(float[] out, int bands);

    public static String errMsg(int code) {
        switch (code) {
            case 0:   return "成功";
            case -1:  return "路径解析失败";
            case -2:  return "文件打不开（路径不存在或无权限）";
            case -3:  return "不是合法的 WAV 文件";
            case -4:  return "内存分配失败";
            case -5:  return "声卡打开失败（可能被其他程序占用）";
            default:  return "未知错误 " + code;
        }
    }
}
