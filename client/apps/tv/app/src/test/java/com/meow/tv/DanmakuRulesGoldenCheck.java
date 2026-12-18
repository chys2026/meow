package com.meow.tv;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 跨端 golden 校验（Android 侧）：不依赖 Android 运行时，直接跑生产类 DanmakuRules。
 *
 * 用法：javac DanmakuRules.java DanmakuRulesGoldenCheck.java && java ... <golden-dir>
 * 通过则打印 OK raw/filtered/kept/rules。
 */
public class DanmakuRulesGoldenCheck {
    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args.length > 0 ? args[0] : "client/shared/danmaku-golden");
        String xml = new String(Files.readAllBytes(dir.resolve("parity.xml")), StandardCharsets.UTF_8);
        String block = new String(Files.readAllBytes(dir.resolve("parity.block.txt")), StandardCharsets.UTF_8);
        String expected = new String(Files.readAllBytes(dir.resolve("parity.expected.tsv")), StandardCharsets.UTF_8).trim();
        DanmakuRules.Result r = DanmakuRules.parse(xml, 0, block);
        StringBuilder sb = new StringBuilder();
        for (DanmakuRules.Item it : r.items) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(it.timeMs).append('\t').append(it.mode).append('\t').append(it.text);
        }
        String got = sb.toString();
        if (!got.equals(expected)) {
            System.err.println("MISMATCH\n-- expected --\n" + expected + "\n-- got --\n" + got);
            System.exit(1);
        }
        System.out.println("OK raw=" + r.raw + " filtered=" + r.filtered
                + " kept=" + r.items.size() + " rules=" + r.rules);
    }
}