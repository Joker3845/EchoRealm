package audio.player;

/** 切歌稳定性测试：A→B→A 各播 8 秒，捕捉"切歌后无声/位置停滞" */
public class TestSwitch {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) { System.out.println("usage: TestSwitch <wavA> <wavB>"); return; }
        AudioEngine.setVolume(15);
        String a = args[0], b = args[1];
        long stall = 0;
        for (int round = 1; round <= 3; round++) {
            System.out.println("=== round " + round + " play A ===");
            int r = AudioEngine.play(a);
            System.out.println("playA=" + r + " dur=" + AudioEngine.getDuration());
            long last = -1;
            for (int i = 0; i < 8; i++) {
                Thread.sleep(1000);
                long pos = AudioEngine.getPosition();
                int st = AudioEngine.getState();
                System.out.println("  A t=" + i + "s pos=" + pos + " st=" + st);
                if (last >= 0 && pos == last) stall++;
                last = pos;
                if (st == 0) { System.out.println("  A EARLY_STOP at " + i + "s"); break; }
            }
            System.out.println("=== round " + round + " play B ===");
            r = AudioEngine.play(b);
            System.out.println("playB=" + r + " dur=" + AudioEngine.getDuration());
            last = -1;
            for (int i = 0; i < 8; i++) {
                Thread.sleep(1000);
                long pos = AudioEngine.getPosition();
                int st = AudioEngine.getState();
                System.out.println("  B t=" + i + "s pos=" + pos + " st=" + st);
                if (last >= 0 && pos == last) stall++;
                last = pos;
                if (st == 0) { System.out.println("  B EARLY_STOP at " + i + "s"); break; }
            }
        }
        AudioEngine.stop();
        System.out.println("DONE stalls=" + stall);
    }
}
