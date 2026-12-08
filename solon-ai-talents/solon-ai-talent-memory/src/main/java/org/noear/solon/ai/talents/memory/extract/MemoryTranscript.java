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
package org.noear.solon.ai.talents.memory.extract;

import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.SystemMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.lang.Preview;

import java.util.List;

/**
 * 把对话整理成给记忆提取子代理看的文本（不复制主会话上下文，只给这段对话）
 *
 * <p>系统注入的用户消息（带 {@code source} 元数据，如项目规范、记忆索引、任务通知）与系统消息不计入；
 * 工具结果只留开头一段；总长超出上限时保留末尾（最近的对话最重要）。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MemoryTranscript {
    /** 转写文本缺省上限（字符） */
    public static final int DEFAULT_MAX_CHARS = 60_000;
    /** 单条工具结果最多保留的字符 */
    static final int TOOL_RESULT_MAX = 1_500;
    /** 单个工具调用参数最多保留的字符 */
    static final int TOOL_ARGS_MAX = 300;
    /** 有效用户发言的最少「词」数（中日韩文字按字计） */
    static final int MIN_USER_WORDS = 4;

    private MemoryTranscript() {
    }

    /** 是否为宿主注入的用户消息（不是用户本人说的） */
    public static boolean isInjected(ChatMessage m) {
        return m instanceof UserMessage && m.hasMetadata("source");
    }

    /** 计入转写的消息数 */
    public static int countVisible(List<ChatMessage> messages) {
        int n = 0;
        for (ChatMessage m : messages) {
            if (!(m instanceof SystemMessage) && !isInjected(m)) {
                n++;
            }
        }
        return n;
    }

    /**
     * 是否含有值得提取的用户发言（至少一条非注入的用户消息达到 {@link #MIN_USER_WORDS} 个词）
     */
    public static boolean hasUserProse(List<ChatMessage> messages) {
        for (ChatMessage m : messages) {
            if (m instanceof UserMessage && !isInjected(m) && wordCount(m.getContent()) >= MIN_USER_WORDS) {
                return true;
            }
        }
        return false;
    }

    static int wordCount(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isIdeographic(c) || isKana(c) || isHangul(c)) {
                n++;
                inWord = false;
            } else if (Character.isLetterOrDigit(c)) {
                if (!inWord) {
                    n++;
                    inWord = true;
                }
            } else {
                inWord = false;
            }
        }
        return n;
    }

    private static boolean isKana(char c) {
        return (c >= '\u3040' && c <= '\u30FF');
    }

    private static boolean isHangul(char c) {
        return (c >= '\uAC00' && c <= '\uD7AF');
    }

    /**
     * 渲染转写文本
     *
     * @param maxChars 总长上限（超出时从前面截掉，并在开头标注）
     */
    public static String render(List<ChatMessage> messages, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            if (m instanceof SystemMessage || isInjected(m)) {
                continue;
            }
            if (m instanceof UserMessage) {
                append(sb, "[user]", m.getContent());
            } else if (m instanceof AssistantMessage) {
                AssistantMessage am = (AssistantMessage) m;
                String text = am.getText();
                if (text != null && !text.trim().isEmpty()) {
                    append(sb, "[assistant]", text);
                }
                if (am.getToolCalls() != null) {
                    for (ToolCall call : am.getToolCalls()) {
                        String args = call.getArgumentsStr();
                        append(sb, "[tool_call]", call.getName() + " " + clip(args == null ? "" : args, TOOL_ARGS_MAX));
                    }
                }
            } else if (m instanceof ToolMessage) {
                ToolMessage tm = (ToolMessage) m;
                append(sb, "[tool_result " + tm.getName() + (tm.isError() ? " error" : "") + "]",
                        clip(tm.getContent() == null ? "" : tm.getContent(), TOOL_RESULT_MAX));
            }
        }
        if (sb.length() > maxChars) {
            int cut = sb.length() - maxChars;
            int nl = sb.indexOf("\n", cut);
            return "[...earlier messages omitted...]\n" + sb.substring(nl < 0 ? cut : nl + 1);
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String role, String text) {
        sb.append(role).append(' ').append(text == null ? "" : text.trim()).append("\n\n");
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
