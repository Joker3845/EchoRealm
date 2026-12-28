package audio.player;

/**
 * TestPlayer — 命令行自测：加载 C 引擎播放 test.wav 3 秒后停止。
 */
public class TestPlayer {
    public static void main(String[] args) throws Exception {
        System.out.println("C 引擎可用: " + AudioEngine.AVAILABLE);
        int r = AudioEngine.play(args.length > 0 ? args[0] : "test.wav");
        System.out.println("play 返回值: " + r + " (" + AudioEngine.errMsg(r) + ")");
        if (r != 0) System.exit(1);
        Thread.sleep(3000);
        System.out.println("3秒后 状态=" + AudioEngine.getState() + " 位置=" + AudioEngine.getPosition() + "ms 时长=" + AudioEngine.getDuration() + "ms");
        AudioEngine.pause();
        Thread.sleep(800);
        System.out.println("暂停后 状态=" + AudioEngine.getState());
        AudioEngine.resume();
        Thread.sleep(800);
        System.out.println("恢复后 状态=" + AudioEngine.getState());
        AudioEngine.setVolume(50);
        AudioEngine.stop();
        System.out.println("已停止 状态=" + AudioEngine.getState());
        System.out.println("测试完成");
    }
}
