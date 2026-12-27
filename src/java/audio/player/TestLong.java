package audio.player;

/** 长播放稳定性测试：播放 70 秒，每秒打位置，捕捉"响一会没声"的中途停滞 */
public class TestLong {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) { System.out.println("usage: TestLong <wav>"); return; }
        AudioEngine.setVolume(15);
        int r = AudioEngine.play(args[0]);
        System.out.println("play=" + r + " dur=" + AudioEngine.getDuration());
        long stall = 0, back = 0, lastPos = -1;
        for (int i = 0; i < 70; i++) {
            Thread.sleep(1000);
            long pos = AudioEngine.getPosition();
            int st = AudioEngine.getState();
            System.out.println("t=" + i + "s pos=" + pos + " st=" + st);
            if (lastPos >= 0) {
                if (pos == lastPos) stall++;
                if (pos < lastPos) back++;
            }
            lastPos = pos;
            if (st == 0) { System.out.println("EARLY_STOP at t=" + i + "s pos=" + pos); break; }
        }
        AudioEngine.stop();
        System.out.println("DONE stalls=" + stall + " backs=" + back + " final=" + AudioEngine.getPosition());
    }
}
