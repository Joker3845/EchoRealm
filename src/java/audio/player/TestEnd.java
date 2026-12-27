package audio.player;

/** TestEnd — WASAPI 自然播完自动结束验证 */
public class TestEnd {
    public static void main(String[] args) throws Exception {
        if (!AudioEngine.AVAILABLE) { System.out.println("ENGINE_UNAVAILABLE"); return; }
        String path = args[0];
        AudioEngine.setVolume(15);
        int r = AudioEngine.play(path);
        System.out.println("play=" + r);
        if (r != 0) return;
        long dur = AudioEngine.getDuration();
        System.out.println("dur=" + dur + "ms");
        /* 等 6 秒（3s 歌 + 余量），应自然结束 */
        int state = AudioEngine.getState();
        for (int i = 0; i < 60 && state == 1; i++) {
            Thread.sleep(100);
            state = AudioEngine.getState();
        }
        long pos = AudioEngine.getPosition();
        System.out.println("final state=" + state + " pos=" + pos + "ms (期望 0=STOPPED 且接近 dur=" + dur + ")");
        System.out.println("RESULT: " + (state == 0 && pos >= dur - 500 ? "PASS" : "CHECK") + " (pos=" + pos + ")");
        /* 再播一次（复用已自然结束的引擎，验证不泄漏/不残留） */
        int r2 = AudioEngine.play(path);
        Thread.sleep(1200);
        long p2 = AudioEngine.getPosition();
        AudioEngine.stop();
        System.out.println("replay=" + r2 + " pos1200=" + p2 + "ms state=" + AudioEngine.getState());
        System.out.println("REPLAY_RESULT: " + (r2 == 0 && p2 > 500 ? "PASS" : "CHECK"));
    }
}
