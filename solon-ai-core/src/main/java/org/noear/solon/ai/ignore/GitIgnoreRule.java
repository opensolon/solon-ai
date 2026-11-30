/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.ignore;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@code .gitignore} 的一行规则（已编译）。
 *
 * <p>语义对齐 git 文档（gitignore(5)）：</p>
 * <ul>
 *   <li>空行与 {@code #} 开头的行不是规则；{@code \#}、{@code \!} 转义；行尾空格去掉（反斜杠转义的除外）；</li>
 *   <li>{@code !} 取反；结尾 {@code /} 只匹配目录；</li>
 *   <li>开头或中间带 {@code /} 的规则相对所在 {@code .gitignore} 的目录锚定；否则在任意深度按名字匹配；</li>
 *   <li>{@code *}、{@code ?}、{@code [...]} 都不跨 {@code /}；开头 {@code **}{@code /}、结尾 {@code /**}、
 *   中间 {@code /**}{@code /} 跨目录；其余连续星号等同 {@code *}；</li>
 *   <li>区分大小写（与 deepseek-harness 一致，不读 {@code core.ignorecase}）。</li>
 * </ul>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
final class GitIgnoreRule {
    private final String source;
    private final boolean negated;
    private final boolean dirOnly;
    /** 是否锚定：锚定时匹配相对所在目录的完整路径，否则只匹配名字（最后一段） */
    private final boolean anchored;
    /**
     * 快速路径（常见规则不走正则）：{@link #literal} 非空时整串相等；{@link #suffix} 非空时名字以它结尾（{@code *.log}）；
     * 都为空时用 {@link #pattern}。
     */
    private final String literal;
    private final String suffix;
    private final Pattern pattern;

    private GitIgnoreRule(String source, boolean negated, boolean dirOnly, boolean anchored,
                          String literal, String suffix, Pattern pattern) {
        this.source = source;
        this.negated = negated;
        this.dirOnly = dirOnly;
        this.anchored = anchored;
        this.literal = literal;
        this.suffix = suffix;
        this.pattern = pattern;
    }

    /**
     * 解析一行；不是规则（空行、注释、无法编译）时返回 null。
     *
     * @param line 一行原文（不含换行符）
     */
    static GitIgnoreRule parse(String line) {
        if (line == null) {
            return null;
        }
        String text = line;
        // CRLF 文件：git 去掉行尾的 \r
        if (text.endsWith("\r")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty() || text.charAt(0) == '#') {
            return null;
        }
        text = trimTrailingSpaces(text);
        if (text.isEmpty()) {
            return null;
        }

        boolean negated = false;
        if (text.charAt(0) == '!') {
            negated = true;
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            return null;
        }

        boolean dirOnly = false;
        if (text.endsWith("/") && !isEscaped(text, text.length() - 1)) {
            dirOnly = true;
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty()) {
            return null;
        }

        boolean anchored = hasUnescapedSlash(text);
        if (text.charAt(0) == '/') {
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            return null;
        }

        String literal = hasGlobMeta(text) ? null : unescape(text);
        if (literal != null) {
            return new GitIgnoreRule(line, negated, dirOnly, anchored, literal, null, null);
        }
        // 未锚定的 *xxx（xxx 无通配符）：名字里没有 /，等价于「以 xxx 结尾」
        if (!anchored && text.length() > 1 && text.charAt(0) == '*' && text.charAt(1) != '*'
                && !hasGlobMeta(text.substring(1))) {
            return new GitIgnoreRule(line, negated, dirOnly, false, null, unescape(text.substring(1)), null);
        }
        try {
            Pattern compiled = Pattern.compile(toRegex(text), Pattern.DOTALL);
            return new GitIgnoreRule(line, negated, dirOnly, anchored, null, null, compiled);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    /**
     * 是否命中。
     *
     * @param relPath 相对所在 {@code .gitignore} 目录的路径（{@code /} 分隔，不以 {@code /} 开头）
     * @param dir     是否目录
     */
    boolean matches(String relPath, boolean dir) {
        int idx = relPath.lastIndexOf('/');
        return matches(relPath, idx < 0 ? relPath : relPath.substring(idx + 1), dir);
    }

    /**
     * 同 {@link #matches(String, boolean)}，名字（最后一段）由调用方算好传入（同一路径要比对多条规则）。
     */
    boolean matches(String relPath, String name, boolean dir) {
        if (dirOnly && !dir) {
            return false;
        }
        String target = anchored ? relPath : name;
        if (literal != null) {
            return literal.equals(target);
        }
        if (suffix != null) {
            return target.endsWith(suffix);
        }
        return pattern.matcher(target).matches();
    }

    boolean isNegated() {
        return negated;
    }

    @Override
    public String toString() {
        return source;
    }

    // ---------------------------------------------------------------- 解析辅助

    /** 去掉行尾未被反斜杠转义的空格（只去空格，不去制表符，与 git 一致） */
    private static String trimTrailingSpaces(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ' && !isEscaped(text, end - 1)) {
            end--;
        }
        return text.substring(0, end);
    }

    /** 位置 idx 的字符是否被奇数个反斜杠转义 */
    private static boolean isEscaped(String text, int idx) {
        int count = 0;
        for (int i = idx - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
            count++;
        }
        return (count & 1) == 1;
    }

    /** 是否含未转义的通配符（* ? [） */
    private static boolean hasGlobMeta(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '*' || c == '?' || c == '[') {
                return true;
            }
        }
        return false;
    }

    /** 去掉转义反斜杠（行尾单独的反斜杠按字面保留，与 toRegex 一致） */
    private static String unescape(String text) {
        if (text.indexOf('\\') < 0) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                c = text.charAt(++i);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean hasUnescapedSlash(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '/') {
                return true;
            }
        }
        return false;
    }

    /**
     * glob → 正则（整串匹配）。
     */
    static String toRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        int n = glob.length();
        int i = 0;
        while (i < n) {
            char c = glob.charAt(i);
            if (c == '*') {
                int j = i;
                while (j < n && glob.charAt(j) == '*') {
                    j++;
                }
                boolean doubleStar = (j - i) == 2;
                boolean atSegmentStart = i == 0 || glob.charAt(i - 1) == '/';
                boolean atSegmentEnd = j == n || glob.charAt(j) == '/';
                if (doubleStar && atSegmentStart && atSegmentEnd) {
                    if (j == n) {
                        // 结尾 /**（或整条规则就是 **）：匹配其下一切
                        sb.append(".*");
                    } else {
                        // 开头 **/ 或中间 /**/：零个或多个目录
                        sb.append("(?:.*/)?");
                        j++; // 吃掉紧随的 /
                    }
                } else {
                    sb.append("[^/]*");
                }
                i = j;
            } else if (c == '?') {
                sb.append("[^/]");
                i++;
            } else if (c == '[') {
                int end = appendBracket(glob, i, sb);
                if (end < 0) {
                    sb.append("\\[");
                    i++;
                } else {
                    i = end;
                }
            } else if (c == '\\') {
                if (i + 1 < n) {
                    appendLiteral(sb, glob.charAt(i + 1));
                    i += 2;
                } else {
                    appendLiteral(sb, '\\');
                    i++;
                }
            } else {
                appendLiteral(sb, c);
                i++;
            }
        }
        return sb.toString();
    }

    private static void appendLiteral(StringBuilder sb, char c) {
        if ("\\.[]{}()*+-?^$|".indexOf(c) >= 0) {
            sb.append('\\');
        }
        sb.append(c);
    }

    /**
     * 解析 {@code [...]}，写入正则字符类；返回 {@code ]} 之后的位置，未闭合时返回 -1。
     */
    private static int appendBracket(String glob, int start, StringBuilder out) {
        int n = glob.length();
        int i = start + 1;
        boolean negate = false;
        if (i < n && (glob.charAt(i) == '!' || glob.charAt(i) == '^')) {
            negate = true;
            i++;
        }
        StringBuilder items = new StringBuilder();
        boolean first = true;
        while (i < n) {
            char c = glob.charAt(i);
            if (c == ']' && !first) {
                if (items.length() == 0) {
                    out.append(negate ? "[^/]" : "(?!)");
                } else if (negate) {
                    out.append("[^/").append(items).append(']');
                } else {
                    out.append("(?!/)[").append(items).append(']');
                }
                return i + 1;
            }
            first = false;
            if (c == '[' && i + 1 < n && glob.charAt(i + 1) == ':') {
                int close = glob.indexOf(":]", i + 2);
                if (close > 0) {
                    String posix = posixClass(glob.substring(i + 2, close));
                    if (posix != null) {
                        items.append(posix);
                    }
                    i = close + 2;
                    continue;
                }
            }
            char lo = c;
            if (c == '\\' && i + 1 < n) {
                lo = glob.charAt(++i);
            }
            i++;
            // 区间 a-z（'-' 紧挨 ']' 时按字面）
            if (i + 1 < n && glob.charAt(i) == '-' && glob.charAt(i + 1) != ']') {
                char hi = glob.charAt(i + 1);
                i += 2;
                if (hi == '\\' && i < n) {
                    hi = glob.charAt(i++);
                }
                if (lo <= hi) {
                    items.append(classChar(lo)).append('-').append(classChar(hi));
                }
                continue;
            }
            items.append(classChar(lo));
        }
        return -1;
    }

    private static String classChar(char c) {
        if ("\\[]^-&".indexOf(c) >= 0) {
            return "\\" + c;
        }
        return String.valueOf(c);
    }

    private static String posixClass(String name) {
        switch (name) {
            case "alnum": return "\\p{Alnum}";
            case "alpha": return "\\p{Alpha}";
            case "blank": return "\\p{Blank}";
            case "cntrl": return "\\p{Cntrl}";
            case "digit": return "\\p{Digit}";
            case "graph": return "\\p{Graph}";
            case "lower": return "\\p{Lower}";
            case "print": return "\\p{Print}";
            case "punct": return "\\p{Punct}";
            case "space": return "\\p{Space}";
            case "upper": return "\\p{Upper}";
            case "xdigit": return "\\p{XDigit}";
            default: return null;
        }
    }
}
