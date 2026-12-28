package audio.player;

/** TestProgress — 检测播放时位置是否持续推进（验证回调补数据） */
public class TestProgress {
    public static void main(String[] args) throws Exception {
        int r = AudioEngine.play(args.length > 0 ? args[0] : "test.wav");
        System.out.println("play=" + r);
        for (int i = 0; i < 8; i++) {
            Thread.sleep(2000);
            System.out.println("t=" + ((i + 1) * 2) + "s  state=" + AudioEngine.getState()
                    + "  pos=" + AudioEngine.getPosition() + "ms");
        }
        AudioEngine.stop();
        System.out.println("done");
    }
}
