package audio.player;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** LrcTest — 验证 LRC 歌词解析 */
public class LrcTest {
    public static void main(String[] args) throws Exception {
        File f = new File(System.getProperty("java.io.tmpdir"), "echorealm_lrc_test.lrc");
        String content = "[ti:测试]\n" +
                "[00:01.00]第一行歌词\n" +
                "[00:03.50]第二行歌词\n" +
                "[00:05.25]第三行歌词\n" +
                "[00:08.00][00:20.00]重复行\n";
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(content.getBytes(StandardCharsets.UTF_8));
        }
        List<MusicPlayerApp.LrcLine> lines = MusicPlayerApp.parseLrc(f);
        for (MusicPlayerApp.LrcLine l : lines) {
            System.out.println(l.timeMs + "ms | " + l.text);
        }
        System.out.println("共 " + lines.size() + " 行");
        f.delete();
    }
}
