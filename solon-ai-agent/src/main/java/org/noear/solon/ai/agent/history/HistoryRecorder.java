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
package org.noear.solon.ai.agent.history;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 一轮对话的历史记录器（每轮一个，挂在 trace 上随快照持久化，HITL 恢复后沿用；框架内部使用，不承诺兼容）
 *
 * <p>一轮开始时按本轮生效策略定档（{@link #begin}），每个工具调用批次完成时记录（{@link #onBatch}），
 * 一轮结束时给最终答复打历史标记（{@link #seal}）。标记只存在消息的 metadata 里，方言不会把它发给模型。</p>
 *
 * @author noear
 * @since 4.2.0
 */
@Internal
@Preview("4.2.0")
public final class HistoryRecorder implements Serializable {
    private static final Logger LOG = LoggerFactory.getLogger(HistoryRecorder.class);

    /** 消息种类 */
    static final String META_KIND = "_kind";
    /** 种类：挂起（HITL 等待）时写入的占位答复，完整回放时跳过 */
    static final String KIND_PENDING = "pending";
    /** 过程消息产生时的工具调用风格（NATIVE_TOOL / TEXT） */
    static final String META_STYLE = "_style";
    /** 最终答复上的工具记录（DIGEST 及以上） */
    static final String META_DIGEST = "_digest";
    /** 最终答复上的旁路日志提交标记（值为本轮日志的估算 token，加载时先按它算预算；FULL） */
    static final String META_JOURNAL = "_journal";

    /** 工具记录：单行参数上限 */
    static final int DIGEST_ARGS_MAX = 200;
    /** 工具记录：单行结果上限 */
    static final int DIGEST_RESULT_MAX = 300;
    /** 工具记录：每轮最多行数 */
    static final int DIGEST_LINES_MAX = 30;
    /** 工具记录：每轮总字符上限 */
    static final int DIGEST_CHARS_MAX = 2000;
    /** 单个媒体块的估算 token */
    static final int MEDIA_TOKENS = 1600;

    private static volatile boolean warnedNoJournal;

    /** 本轮记录档位（枚举名，随快照持久化；缺省只记结论） */
    private String level;
    /** 本轮的工具记录（DIGEST 及以上） */
    private final List<String> digest = new CopyOnWriteArrayList<>();
    /** 本轮已写入旁路日志的估算 token（FULL；只由执行线程累加，中断时可能由别的线程读取） */
    private volatile long journalTokens;

    /**
     * 只记结论（团队成员、反序列化用）
     */
    public HistoryRecorder() {
    }

    /**
     * 开始一轮：按本轮生效策略定档（会话不支持旁路日志时 FULL 降为 DIGEST）
     *
     * @param policy  本轮生效的历史策略（null 视为 simple）
     * @param session 会话
     */
    public static HistoryRecorder begin(@Nullable HistoryPolicy policy, @Nullable AgentSession session) {
        HistoryLevel level = policy == null ? null : policy.requiredLevel();
        if (level == null) {
            level = HistoryLevel.FINAL;
        }

        if (level == HistoryLevel.FULL && (session == null || session.getRunJournal() == null)) {
            if (warnedNoJournal == false) {
                warnedNoJournal = true;
                LOG.warn("History level FULL requires AgentSession#getRunJournal(), session {} does not support it, downgrade to DIGEST",
                        session == null ? null : session.getClass().getName());
            }
            level = HistoryLevel.DIGEST;
        }

        HistoryRecorder recorder = new HistoryRecorder();
        recorder.level = level.name();
        return recorder;
    }

    /**
     * 本轮记录档位
     */
    public HistoryLevel getLevel() {
        if (level != null) {
            for (HistoryLevel v : HistoryLevel.values()) {
                if (v.name().equals(level)) {
                    return v;
                }
            }
        }
        return HistoryLevel.FINAL;
    }

    /**
     * 记录一个已完成的工具调用批次（与工作记忆同一成套边界；记录失败只告警，不影响推理）
     *
     * @param style 工具调用风格（如 NATIVE_TOOL / TEXT）
     */
    public void onBatch(AgentSession session, String runId, @Nullable String style,
                        AssistantMessage reason, List<ChatMessage> results) {
        HistoryLevel level = getLevel();
        if (level == HistoryLevel.FINAL || reason == null || results == null || results.isEmpty()) {
            return;
        }

        try {
            digest.addAll(digestLines(reason, results));

            RunJournal journal = (level == HistoryLevel.FULL && session != null) ? session.getRunJournal() : null;
            if (journal != null) {
                List<ChatMessage> batch = journalBatch(runId, style, reason, results);
                journal.append(runId, batch);
                //加载时先按它算预算，只读最终要完整回放的轮次
                journalTokens += Math.max(1, estimateTokens(batch));
            }
        } catch (Throwable e) {
            LOG.warn("Record history batch failed, runId={}: {}", runId, e.toString());
        }
    }

    /**
     * 给本轮的最终答复打历史标记：挂起占位、工具记录、旁路日志提交标记
     */
    public void seal(AssistantMessage finalMessage, AgentSession session) {
        if (session.isPending()) {
            finalMessage.addMetadata(META_KIND, KIND_PENDING);
            return;
        }

        mark(finalMessage);
    }

    /**
     * 给中断时补写的收尾答复（如宿主写入的取消消息）打标记：中断标记、工具记录、旁路日志提交标记。
     *
     * <p>被中断的一轮不会走到 {@link #seal}，收尾答复由宿主补写。中断标记（{@link AgentTrace#META_INTERRUPTED}）
     * 任何档位都打：加载时据此不回放收尾文案，改为在该轮过程之后补一条 {@link #INTERRUPTED_MARKER}。
     * 与 {@link #seal} 的区别：不看会话的挂起状态（收尾答复不是挂起占位，标成挂起会让加载时跳过它）。</p>
     *
     * <p>可在执行线程之外调用，只读记录器的当前状态。完整档位下旁路日志提交标记至少为 1：它表示「本轮日志已提交」，
     * 取消消息先于停止执行线程写入，之后才完成的批次（如被打断的那批工具）照样写进旁路日志，加载时按 runId 整轮读取；
     * 日志实际为空时加载会自动降档。标记失败只告警，不影响收尾答复的写入。</p>
     *
     * @since 4.2.0
     */
    public void sealInterrupted(AssistantMessage message) {
        try {
            message.addMetadata(AgentTrace.META_INTERRUPTED, true);
            mark(message, true);
        } catch (Throwable e) {
            LOG.warn("Seal interrupted history failed: {}", e.toString());
        }
    }

    private void mark(AssistantMessage finalMessage) {
        mark(finalMessage, false);
    }

    private void mark(AssistantMessage finalMessage, boolean interrupted) {
        HistoryLevel level = getLevel();
        if (level == HistoryLevel.FINAL) {
            return;
        }

        String text = joinDigest(digest);
        if (text != null && text.isEmpty() == false) {
            finalMessage.addMetadata(META_DIGEST, text);
        }

        long tokens = journalTokens;
        if (level == HistoryLevel.FULL && interrupted) {
            tokens = Math.max(1L, tokens);
        }
        if (level == HistoryLevel.FULL && tokens > 0) {
            finalMessage.addMetadata(META_JOURNAL, tokens);
        }
    }

    /**
     * 加载历史时在被中断的一轮之后补的用户消息（只在组装请求时生成，不存进会话；固定英文）
     */
    static final String INTERRUPTED_MARKER = "[Request interrupted by user]";

    /**
     * 中断标记消息的元数据（值为 true；只在组装请求时存在）
     */
    static final String META_MARKER = "_interruptedMarker";

    /**
     * 是否为被中断一轮的收尾答复
     *
     * @since 4.2.0
     */
    public static boolean isInterrupted(ChatMessage msg) {
        return msg != null && Boolean.TRUE.equals(asBool(msg.getMetadata().get(AgentTrace.META_INTERRUPTED)));
    }

    /**
     * 收尾答复的正文是否为中断前已流出的半截文本
     */
    public static boolean isPartial(ChatMessage msg) {
        return msg != null && Boolean.TRUE.equals(asBool(msg.getMetadata().get(AgentTrace.META_PARTIAL)));
    }

    /**
     * 中断标记对应的用户消息（带该轮 runId，界面按它区分往轮与本轮）
     */
    static ChatMessage interruptedMarker(ChatMessage src) {
        ChatMessage marker = ChatMessage.ofUser(INTERRUPTED_MARKER);
        Object rid = src == null ? null : src.getMetadata().get(AgentTrace.META_RUN_ID);
        if (rid != null) {
            marker.addMetadata(AgentTrace.META_RUN_ID, rid);
        }
        marker.addMetadata(META_MARKER, true);
        return marker;
    }

    /**
     * 是否为一轮已经落定的最终答复（助手消息，不是挂起占位，也不是被中断一轮的收尾答复）。
     *
     * <p>停止方据此判定「这一轮已经有结论」，不再补写收尾答复（否则会顶掉真实结论）。</p>
     *
     * @since 4.2.0
     */
    public static boolean isSettledFinal(ChatMessage msg) {
        return msg instanceof AssistantMessage
                && KIND_PENDING.equals(msg.getMetadata().get(META_KIND)) == false
                && isInterrupted(msg) == false;
    }

    /**
     * 把中断标记并进紧跟它的用户消息（只作用于发给模型的请求副本，不改会话）。
     *
     * <p>中断标记是用户消息，后面总是下一轮的用户消息；有的服务要求角色严格交替，连续两条用户消息会被拒。
     * 并成一条：标记在前、空行分隔，保留后一条的媒体与元数据。规则固定，前缀缓存不受影响。
     * 没有可并的标记时原样返回。</p>
     *
     * @since 4.2.0
     */
    public static List<ChatMessage> foldInterruptedMarkers(List<ChatMessage> messages) {
        if (messages == null || messages.size() < 2) {
            return messages;
        }

        List<ChatMessage> out = null;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            ChatMessage next = (i + 1 < messages.size()) ? messages.get(i + 1) : null;

            if (isMarker(m) && next instanceof UserMessage && isMarker(next) == false) {
                if (out == null) {
                    out = new ArrayList<>(messages.subList(0, i));
                }
                out.add(prefixUser((UserMessage) next, m.getContent()));
                i++; //后一条已并入
                continue;
            }

            if (out != null) {
                out.add(m);
            }
        }

        return out == null ? messages : out;
    }

    private static boolean isMarker(ChatMessage msg) {
        return msg instanceof UserMessage
                && Boolean.TRUE.equals(asBool(msg.getMetadata().get(META_MARKER)));
    }

    private static ChatMessage prefixUser(UserMessage user, String prefix) {
        List<ContentBlock> blocks = user.getBlocks();
        String text = user.getContent();
        String merged = (text == null || text.isEmpty()) ? prefix : prefix + "\n\n" + text;

        List<ContentBlock> medias = new ArrayList<>();
        if (blocks != null) {
            for (ContentBlock b : blocks) {
                if ((b instanceof TextBlock) == false) {
                    medias.add(b);
                }
            }
        }

        UserMessage copy = medias.isEmpty() ? ChatMessage.ofUser(merged) : ChatMessage.ofUser(merged, medias);
        copy.addMetadata(new LinkedHashMap<>(user.getMetadata()));
        return copy;
    }

    private static Boolean asBool(Object v) {
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        return v == null ? null : Boolean.valueOf(String.valueOf(v));
    }

    /**
     * 一个工具调用批次的工具记录（每个工具一行）
     */
    static List<String> digestLines(AssistantMessage reason, List<ChatMessage> results) {
        List<String> lines = new ArrayList<>();
        if (results == null || results.isEmpty()) {
            return lines;
        }

        Map<String, ToolCall> calls = new HashMap<>();
        if (reason != null && reason.getToolCalls() != null) {
            for (ToolCall call : reason.getToolCalls()) {
                if (call.getId() != null) {
                    calls.put(call.getId(), call);
                }
            }
        }

        for (ChatMessage msg : results) {
            if (msg instanceof ToolMessage) {
                ToolMessage tm = (ToolMessage) msg;
                ToolCall call = calls.get(tm.getToolCallId());
                String args = call == null ? "" : argsOf(call);
                lines.add("- " + tm.getName() + "(" + abbreviate(args, DIGEST_ARGS_MAX) + ") -> "
                        + (tm.isError() ? "[error] " : "")
                        + abbreviate(oneLine(tm.getContent()), DIGEST_RESULT_MAX));
            } else if (msg != null) {
                //文本风格：动作写在助手文本里，结果是 Observation 用户消息
                String action = reason == null ? "" : actionOf(reason.getText());
                lines.add("- " + abbreviate(action, DIGEST_ARGS_MAX) + " -> "
                        + abbreviate(oneLine(msg.getContent()), DIGEST_RESULT_MAX));
            }
        }

        return lines;
    }

    /**
     * 把工具记录合成最终答复上的文本（有总量上限）
     */
    static String joinDigest(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return null;
        }

        StringBuilder buf = new StringBuilder();
        int count = 0;
        for (String line : lines) {
            if (count >= DIGEST_LINES_MAX || buf.length() + line.length() + 1 > DIGEST_CHARS_MAX) {
                buf.append("- ... (").append(lines.size() - count).append(" more)\n");
                break;
            }
            buf.append(line).append('\n');
            count++;
        }

        return buf.toString().trim();
    }

    /**
     * 构造旁路日志批次（深拷贝，去掉思考内容与方言协议状态，打上 runId 与工具调用风格）
     */
    static List<ChatMessage> journalBatch(String runId, String style, AssistantMessage reason, List<ChatMessage> results) {
        List<ChatMessage> batch = new ArrayList<>(results.size() + 1);

        AssistantMessage clean = new AssistantMessage(reason.getText(), "", reason.getToolCalls(), reason.getBlocks());
        batch.add(mark(clean, runId, style));

        for (ChatMessage msg : results) {
            batch.add(mark(ChatMessage.fromJson(ChatMessage.toJson(msg)), runId, style));
        }

        return batch;
    }

    private static ChatMessage mark(ChatMessage msg, String runId, String style) {
        msg.getMetadata().remove(AgentTrace.META_FIRST);
        msg.addMetadata(AgentTrace.META_RUN_ID, runId);
        if (style != null) {
            msg.addMetadata(META_STYLE, style);
        }
        return msg;
    }

    /**
     * 估算消息的 token（与压缩同一编码；媒体按固定值）
     */
    static int estimateTokens(List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage msg : messages) {
            total += 4;
            total += CompressionUtil.countTokens(msg.getContent());

            List<ContentBlock> blocks = null;
            if (msg instanceof AssistantMessage) {
                AssistantMessage am = (AssistantMessage) msg;
                if (am.getToolCalls() != null) {
                    for (ToolCall call : am.getToolCalls()) {
                        total += 10 + CompressionUtil.countTokens(call.getName())
                                + CompressionUtil.countTokens(call.getArgumentsStr());
                    }
                }
                blocks = am.getBlocks();
            } else if (msg instanceof UserMessage) {
                blocks = ((UserMessage) msg).getBlocks();
            }

            if (blocks != null) {
                for (ContentBlock block : blocks) {
                    if (block != null && !(block instanceof TextBlock)) {
                        total += MEDIA_TOKENS;
                    }
                }
            }
        }
        return total;
    }

    private static String argsOf(ToolCall call) {
        if (call.getArgumentsStr() != null && call.getArgumentsStr().isEmpty() == false) {
            return oneLine(call.getArgumentsStr());
        }
        if (call.getArguments() != null && call.getArguments().isEmpty() == false) {
            return oneLine(String.valueOf(call.getArguments()));
        }
        return "";
    }

    private static String actionOf(String text) {
        if (text == null) {
            return "";
        }
        int idx = text.lastIndexOf("Action:");
        return oneLine(idx < 0 ? text : text.substring(idx));
    }

    static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\r', ' ').replace('\n', ' ').trim();
    }

    static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "...";
    }
}
