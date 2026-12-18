package com.meow.tv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 弹幕解析/屏蔽/合并纯 Java 规则（不依赖 Android，可直接跑 golden 校验）。
 *
 * <p>与 Web `danmaku.ts + dmRules.ts`、iOS `VlcDanmakuOverlay.parse +
 * NativeVlcPlayer.splitBlockRules` 共用 `client/shared/danmaku-golden/` 夹具：
 * 支持单/双引号 p 属性、CDATA、两层实体解码、丢弃 mode>=7、纯符号过滤、
 * `/正则/` 与普通词（不区分大小写）屏蔽、同文本 1.5s 内合并 ×N。
 */
public final class DanmakuRules {

    private DanmakuRules() {}

    public static final class Item {
        public final long timeMs;
        public final String text;
        public final int mode;
        public final int color;

        public Item(long timeMs, String text, int mode, int color) {
            this.timeMs = timeMs;
            this.text = text;
            this.mode = mode;
            this.color = color;
        }
    }

    public static final class Result {
        public final List<Item> items;
        public final int raw;
        public final int filtered;
        public final int rules;

        public Result(List<Item> items, int raw, int filtered, int rules) {
            this.items = items;
            this.raw = raw;
            this.filtered = filtered;
            this.rules = rules;
        }
    }

    /** 一条屏蔽规则：正则或普通词（小写不区分大小写）。 */
    private static final class BlockRule {
        final Pattern re;
        final String lower;

        BlockRule(Pattern re, String lower) {
            this.re = re;
            this.lower = lower;
        }
    }

    /** 屏蔽词分词（与网页 splitDmBlockTokens 同口径）。 */
    private static List<String> splitDmBlockTokens(String raw) {
        List<String> out = new ArrayList<>();
        String s = raw == null ? "" : raw;
        StringBuilder cur = new StringBuilder();
        boolean inRe = false;
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inRe) {
                cur.append(ch);
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '/') inRe = false;
                continue;
            }
            if (ch == '/' && cur.toString().trim().isEmpty()) {
                inRe = true;
                cur.append(ch);
                continue;
            }
            if (ch == ',' || ch == '，' || ch == '\n' || ch == '\r') {
                String t = cur.toString().trim();
                if (!t.isEmpty()) out.add(t);
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    private static List<BlockRule> parseDmBlockRules(String raw) {
        List<BlockRule> rules = new ArrayList<>();
        Pattern form = Pattern.compile("^/(.+)/([a-zA-Z]*)$");
        for (String token : splitDmBlockTokens(raw)) {
            Matcher m = form.matcher(token);
            if (m.matches()) {
                String body = m.group(1);
                String flags = m.group(2);
                int f = 0;
                if (flags.indexOf('i') >= 0) f |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                if (flags.indexOf('m') >= 0) f |= Pattern.MULTILINE;
                if (flags.indexOf('s') >= 0) f |= Pattern.DOTALL;
                if (flags.indexOf('u') >= 0) f |= Pattern.UNICODE_CASE;
                try {
                    rules.add(new BlockRule(Pattern.compile(body, f), null));
                    continue;
                } catch (PatternSyntaxException ignored) {
                    /* 非法正则退回普通词匹配，与网页一致 */
                }
            }
            rules.add(new BlockRule(null, token.toLowerCase(Locale.ROOT)));
        }
        return rules;
    }

    private static boolean hasLetterOrDigit(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isLetterOrDigit(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean isBlockedDmText(String text, List<BlockRule> rules) {
        if (text == null || text.isEmpty()) return true;
        if (!hasLetterOrDigit(text)) return true;
        String lower = text.toLowerCase(Locale.ROOT);
        for (BlockRule r : rules) {
            if (r.re != null) {
                if (r.re.matcher(text).find()) return true;
            } else if (r.lower != null && !r.lower.isEmpty() && lower.contains(r.lower)) {
                return true;
            }
        }
        return false;
    }

    public static Result parse(String xml, int offsetMs, String blockCsv) {
        List<Item> out = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return new Result(out, 0, 0, 0);
        List<BlockRule> rules = parseDmBlockRules(blockCsv);
        Pattern tag = Pattern.compile("<d\\b([^>]*)>(.*?)</d>", Pattern.DOTALL);
        Pattern pAttr = Pattern.compile("\\bp\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
        Matcher m = tag.matcher(xml);
        int rawCount = 0;
        List<Item> filtered = new ArrayList<>();
        while (m.find()) {
            rawCount++;
            String attrs = m.group(1) == null ? "" : m.group(1);
            if (attrs.trim().endsWith("/")) continue; // 自闭合空节点
            Matcher pm = pAttr.matcher(attrs);
            if (!pm.find()) continue;
            String pAttrValue = pm.group(1) != null ? pm.group(1) : pm.group(2);
            String rawText = m.group(2) == null ? "" : m.group(2);
            boolean wasCdata = false;
            if (rawText.startsWith("<![CDATA[") && rawText.endsWith("]]>")) {
                rawText = rawText.substring(9, rawText.length() - 3);
                wasCdata = true;
            }
            rawText = rawText.trim();
            if (pAttrValue == null || pAttrValue.isEmpty() || rawText.isEmpty()) continue;
            if (!wasCdata && rawText.indexOf('<') >= 0) continue; // 不规矩 XML 不猜
            String[] p = pAttrValue.split(",");
            if (p.length < 4) continue;
            try {
                double sec = Double.parseDouble(p[0]);
                int mode = (int) Double.parseDouble(p[1]);
                if (mode >= 7) continue; // 高级/代码/BAS：画成文字是乱码
                int color = (int) Double.parseDouble(p[3]);
                // 与网页一致：解两层实体（&amp;lt; → &lt; → <）
                String text = decodeEntities(decodeEntities(rawText));
                if (text.isEmpty()) continue;
                if (isBlockedDmText(text, rules)) continue;
                // XML color 是 RGB；补不透明 alpha，避免 Paint 画成全透明
                int argb = color <= 0 ? 0xFFFFFFFF : (0xFF000000 | (color & 0xFFFFFF));
                long t = (long) (sec * 1000) + offsetMs;
                if (t < 0) t = 0;
                filtered.add(new Item(t, text, mode, argb));
            } catch (Throwable ignored) {
            }
        }
        filtered.sort((a, b) -> Long.compare(a.timeMs, b.timeMs));
        // 同文本 1.5 秒内连发 = 刷屏：合并成一条标 ×N（不修改原始列表）
        final class Merge {
            int idx;
            long time;
            int count;
        }
        Map<String, Merge> last = new HashMap<>();
        for (Item d : filtered) {
            Merge prev = last.get(d.text);
            if (prev != null && Math.abs(d.timeMs - prev.time) < 1_500L) {
                prev.count += 1;
                Item old = out.get(prev.idx);
                out.set(prev.idx, new Item(old.timeMs, d.text + " ×" + prev.count, old.mode, old.color));
                continue;
            }
            Merge cur = new Merge();
            cur.idx = out.size();
            cur.time = d.timeMs;
            cur.count = 1;
            last.put(d.text, cur);
            out.add(d);
        }
        return new Result(out, rawCount, filtered.size(), rules.size());
    }

    /** 解 XML/HTML 预定义与数字实体（含 HEX）；越界/代理区字符忽略。 */
    private static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s == null ? "" : s;
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 12) {
                out.append(c);
                i++;
                continue;
            }
            String ent = s.substring(i + 1, semi);
            boolean ok = false;
            if ("lt".equals(ent)) { out.append('<'); ok = true; }
            else if ("gt".equals(ent)) { out.append('>'); ok = true; }
            else if ("amp".equals(ent)) { out.append('&'); ok = true; }
            else if ("quot".equals(ent)) { out.append('"'); ok = true; }
            else if ("apos".equals(ent) || "#39".equals(ent)) { out.append('\''); ok = true; }
            else if ("#34".equals(ent)) { out.append('"'); ok = true; }
            else if (ent.startsWith("#")) {
                try {
                    int cp = (ent.length() > 2 && (ent.charAt(1) == 'x' || ent.charAt(1) == 'X'))
                            ? Integer.parseInt(ent.substring(2), 16)
                            : Integer.parseInt(ent.substring(1), 10);
                    if (Character.isValidCodePoint(cp) && cp > 0 && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                        out.appendCodePoint(cp);
                        ok = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (ok) i = semi + 1;
            else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}