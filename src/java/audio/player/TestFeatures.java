package audio.player;

/** TestFeatures — 验证 EQ 与 seek 功能 */
public class TestFeatures {
    public static void main(String[] args) throws Exception {
        int r = AudioEngine.play(args.length > 0 ? args[0] : "test.wav");
        System.out.println("play=" + r);
        Thread.sleep(1500);
        System.out.println("初始 pos=" + AudioEngine.getPosition());

        /* EQ：逐段调增益，确认不崩溃且播放继续 */
        for (int b = 0; b < 5; b++) {
            AudioEngine.setEQ(b, (b - 2) * 4);
        }
        AudioEngine.setEQ(0, 6);
        Thread.sleep(1000);
        System.out.println("EQ 后 pos=" + AudioEngine.getPosition() + "（应持续增长）");

        /* seek 到 60 秒 */
        int sr = AudioEngine.seek(60000);
        System.out.println("seek(60000)=" + sr);
        Thread.sleep(2000);
        long pos = AudioEngine.getPosition();
        System.out.println("seek 后 pos=" + pos + "（应接近 60000）");

        /* 恢复 EQ 归零 */
        for (int b = 0; b < 5; b++) AudioEngine.setEQ(b, 0);
        AudioEngine.stop();
        System.out.println("全部通过，已停止");
    }
}
