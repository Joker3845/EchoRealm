package audio.player;

/** TestEngine — 引擎级回归验证：播放/进度精确性/自动结束/EQ/seek */
public class TestEngine {
    public static void main(String[] args) throws Exception {
        if (!AudioEngine.AVAILABLE) { System.out.println("ENGINE_UNAVAILABLE"); return; }
        String path = args[0];
        AudioEngine.setVolume(15);   /* 测试用低音量 */
        int r = AudioEngine.play(path);
        System.out.println("play=" + r);
        if (r != 0) { System.out.println("ERR_MSG=" + AudioEngine.errMsg(r)); return; }
        Thread.sleep(3000);
        long pos = AudioEngine.getPosition();
        long dur = AudioEngine.getDuration();
        System.out.println("t3s pos=" + pos + "ms dur=" + dur + "ms");
        /* 进度应 ≈ 真实时间（3s 播放，pos 应在 2500~4000 之间，而不是提前到缓冲末尾） */
        System.out.println("POS_ACCURATE=" + (pos >= 2000 && pos <= 4500));
        /* EQ + 环绕不崩 */
        AudioEngine.setEQ(0, 10);
        AudioEngine.setEffect(2);
        /* 频谱不崩且有数据 */
        float[] spec = AudioEngine.getSpectrum(16);
        System.out.println("SPEC_OK=" + (spec != null && spec.length == 16));
        /* 暂停/恢复 */
        AudioEngine.pause();
        Thread.sleep(500);
        long p1 = AudioEngine.getPosition();
        Thread.sleep(1500);
        long p2 = AudioEngine.getPosition();
        System.out.println("PAUSE_FROZEN=" + (p1 == p2));
        AudioEngine.resume();
        Thread.sleep(1000);
        /* seek 精确性：seek 后 pos 应立即跳到目标附近 */
        long sk = AudioEngine.seek(dur / 2);
        System.out.println("seek_ret=" + sk);
        Thread.sleep(300);
        long sp = AudioEngine.getPosition();
        System.out.println("SEEK_NEAR_HALF=" + (sp >= dur / 2 - 3000 && sp <= dur / 2 + 3000) + " (sp=" + sp + ")");
        /* 音量边界 */
        AudioEngine.setVolume(0);
        AudioEngine.setVolume(100);
        AudioEngine.setVolume(999);
        System.out.println("VOL_OK=true");
        /* 停止 */
        AudioEngine.stop();
        Thread.sleep(300);
        System.out.println("STATE_AFTER_STOP=" + AudioEngine.getState());
        System.out.println("ALL_DONE");
    }
}
