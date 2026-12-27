package audio.player;

/** TestStable — WASAPI 持续播放稳定性：15 秒内位置单调推进、无卡死 */
public class TestStable {
    public static void main(String[] args) throws Exception {
        if (!AudioEngine.AVAILABLE) { System.out.println("ENGINE_UNAVAILABLE"); return; }
        String path = args[0];
        AudioEngine.setVolume(12);
        int r = AudioEngine.play(path);
        System.out.println("play=" + r);
        if (r != 0) return;
        long prev = -1;
        int stalls = 0, regressions = 0;
        for (int i = 0; i < 75 && AudioEngine.getState() == 1; i++) {   /* 15 秒 */
            Thread.sleep(200);
            long p = AudioEngine.getPosition();
            if (prev >= 0) {
                if (p == prev) stalls++;          /* 位置不动（允许 1-2 次） */
                if (p < prev) regressions++;      /* 位置回退 = 严重 */
            }
            prev = p;
        }
        System.out.println("final pos=" + prev + "ms 停滞次数=" + stalls + " 回退次数=" + regressions
                + " state=" + AudioEngine.getState());
        boolean ok = stalls <= 3 && regressions == 0 && prev > 10000;
        System.out.println("RESULT: " + (ok ? "PASS" : "CHECK"));
        AudioEngine.stop();
    }
}
