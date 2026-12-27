package audio.player;

/** 统一文本清洗：外部来的东西一律先过这里（下载站文件名、标签、拖入文件、工程导入）。
 *
 *  历史教训：某些平台的合唱把 & 写成 JSON 转义 \u0026 却没还原，反斜杠又被清成顿号，
 *  于是满屏「uu0026」。这类脏数据不该由每个面板各写一份规则去兜，入口处洗一次就够。
 */
final class TextSanitizer {

    private TextSanitizer() {}

    /** 名字清洗：u0026 乱码 → 顿号、控制字符 → 空格、压掉多余空白与首尾分隔符 */
    static String cleanName(String s) {
        if (s == null || s.isEmpty()) return s;
        String t = s.replaceAll("(?i)[、\\s]*\\\\+u0026", "、");   /* \\u0026 / 、、u0026 */
        t = t.replaceAll("(?i)[、\\s]*u0026", "、");              /* 漏网的 u0026 */
        t = t.replaceAll("\\p{Cntrl}", " ");                    /* 控制字符 */
        t = t.replaceAll("、{2,}", "、");
        t = t.replaceAll("\\s*、\\s*", "、");
        t = t.replaceAll("[\\s]{2,}", " ").trim();
        return t.replaceAll("^[\\s、]+|[\\s、]+$", "");
    }

    /** 文件名：cleanName 之后再把 Windows 非法字符换成下划线 */
    static String fileName(String s) {
        String t = cleanName(s);
        if (t == null) return "";
        return t.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }
}