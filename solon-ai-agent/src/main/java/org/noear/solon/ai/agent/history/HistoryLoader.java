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

import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.chat.ChatRole;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.chat.tool.ToolResult;

import java.util.*;

/**
 * 分层历史的加载实现：分轮 → 定档 → 预算降档 → 回填结论 → 投影（清洗）
 *
 * <p>所有步骤都是确定性的（同样的会话总是得到同样的输出），避免无谓地打断模型的前缀缓存。</p>
 *
 * @author noear
 * @since 4.2.0
 */
final class HistoryLoader {
    /**
     * 一轮的回放形态（从少到多）。比记录档位 {@link HistoryLevel} 多出两档：丢弃（不回放）与截断（预算降档的中间一级）
     */
    private enum Replay {
        /** 不回放 */
        DROP,
        /** 只留结论 */
        FINAL,
        /** 结论 + 工具记录 */
        DIGEST,
        /** 完整回放，单个工具结果截到 oldToolResultMaxChars（只在超预算时降到这一档） */
        TRIMMED,
        /** 完整回放 */
        FULL;

        Replay lower() {
            return values()[ordinal() - 1];
        }

        Replay atMost(Replay cap) {
            return compareTo(cap) <= 0 ? this : cap;
        }
    }

    static final String DIGEST_OPEN = "<tool-log note=\"historical tool calls of this turn, results may be outdated\">";
    static final String DIGEST_CLOSE = "</tool-log>";

    private final TieredHistoryPolicy policy;
    private final HistoryLoadContext ctx;
    private final RunJournal journal;

    HistoryLoader(TieredHistoryPolicy policy, HistoryLoadContext ctx) {
        this.policy = policy;
        this.ctx = ctx;
        this.journal = ctx.getSession().getRunJournal();
    }

    List<ChatMessage> load() {
        List<Run> runs = group(ctx.getSession().getMessages(), ctx.getCurrentRunId());
        int n = runs.size();
        if (n == 0) {
            return new ArrayList<>();
        }

        int step = policy.getAlignStep();
        int fullStart = start(n, policy.getFullRuns(), step);
        int digestStart = start(n, sat(policy.getFullRuns(), policy.getDigestRuns()), step);
        int keepStart = start(n, policy.getMaxRuns(), step);

        //1. 定档：目标档与该轮实际记录的内容取小（不读旁路日志）
        Replay[] levels = new Replay[n];
        long total = 0;
        for (int i = 0; i < n; i++) {
            Run run = runs.get(i);

            Replay target;
            if (i < keepStart) {
                target = Replay.DROP;
            } else if (i >= fullStart) {
                target = Replay.FULL;
            } else if (i >= digestStart) {
                target = Replay.DIGEST;
            } else {
                target = Replay.FINAL;
            }

            levels[i] = target.atMost(capability(run));
            total += cost(run, levels[i]);
        }

        //2. 预算：从最旧的一块开始逐级降档：完整 → 截断 → 工具记录 → 结论 → 丢弃。
        //   块按对齐步长从下标 0 切分（与分层边界同一套格子），块内有轮次先降到丢弃也不会让下一次越过块边界。
        //   完整档按最终答复上记的日志估算（不读旁路日志），截断档要读日志才算得出，只在超预算时才会读
        long budget = (long) (ctx.getTokenThreshold() * policy.getMaxTokensPercent() / 100D);
        while (total > budget) {
            int first = -1;
            for (int i = 0; i < n; i++) {
                if (levels[i] != Replay.DROP) {
                    first = i;
                    break;
                }
            }

            if (first < 0) {
                break;
            }

            int from = first - first % step;
            int end = Math.min(n, from + step);
            for (int i = first; i < end; i++) {
                if (levels[i] != Replay.DROP) {
                    Run run = runs.get(i);
                    total -= cost(run, levels[i]);
                    levels[i] = levels[i].lower();
                    if (levels[i] == Replay.TRIMMED && policy.getOldToolResultMaxChars() == 0) {
                        levels[i] = levels[i].lower(); //不截断：跳过这一档
                    }
                    total += cost(run, levels[i]);
                }
            }
        }

        //3. 回填：最旧的块要先降到丢弃才轮到下一块，之后往往还要接着降更新的块，那时早先丢弃的结论可能已放得下。
        //   有余量就从最近丢弃的块往更旧方向按块补回「只留结论」，放不下即停（不留空洞，仍是越旧保真越低）；
        //   maxRuns 之外（keepStart 之前）的轮次不补
        int dropEnd = keepStart;
        for (int i = n - 1; i >= keepStart; i--) {
            if (levels[i] == Replay.DROP) {
                dropEnd = i + 1;
                break;
            }
        }
        for (int end = dropEnd; end > keepStart; ) {
            int from = Math.max(keepStart, (end - 1) - (end - 1) % step);
            long add = 0;
            for (int i = from; i < end; i++) {
                if (levels[i] == Replay.DROP) {
                    add += cost(runs.get(i), Replay.FINAL);
                }
            }

            if (total + add > budget) {
                break;
            }

            for (int i = from; i < end; i++) {
                if (levels[i] == Replay.DROP) {
                    levels[i] = Replay.FINAL;
                }
            }
            total += add;
            end = from;
        }

        //4. 投影：只有最终定为完整（或截断）档的轮次才读旁路日志
        List<ChatMessage> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (levels[i] != Replay.DROP) {
                out.addAll(project(runs.get(i), levels[i]));
            }
        }
        return out;
    }

    /**
     * 一轮按某档回放的估算 token（完整档 = 结论档 + 日志估算；不读旁路日志）
     */
    private long cost(Run run, Replay level) {
        switch (level) {
            case DROP:
                return 0;
            case FULL:
                return cost(run, Replay.FINAL) + journalTokens(run);
            default:
                return HistoryRecorder.estimateTokens(project(run, level));
        }
    }

    /**
     * 最终答复上记的日志估算 token（提交标记的值）
     */
    private static long journalTokens(Run run) {
        AssistantMessage fin = run.finalMessage();
        Object v = fin == null ? null : fin.getMetadata().get(HistoryRecorder.META_JOURNAL);
        return v instanceof Number ? Math.max(0L, ((Number) v).longValue()) : 0L;
    }

    /**
     * 读取（每轮最多读一次）并清洗一轮的旁路日志；不能安全回放时返回 null
     *
     * @param trimmed 是否截断单个工具结果
     */
    private List<ChatMessage> journalOf(Run run, boolean trimmed) {
        if (run.journalLoaded == false) {
            run.journalLoaded = true;
            AssistantMessage fin = run.finalMessage();
            String rid = fin == null ? null : (runIdOf(fin) != null ? runIdOf(fin) : run.runId);
            run.journal = (rid == null || journal == null) ? null : journal.load(rid);
        }
        return replayable(run.journal, trimmed);
    }

    /**
     * 对齐后的起点：最近 k 轮的起始下标按 step 向下取整（边界每 step 轮才移动一次）；k 为 0 时一轮都不划入
     */
    static int start(int n, int k, int step) {
        if (k <= 0) {
            return n;
        }
        if (k >= n) {
            return 0;
        }
        int v = n - k;
        return (v / step) * step;
    }

    private static int sat(int a, int b) {
        long v = (long) a + b;
        return v >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
    }

    // ---------------- 分轮 ----------------

    static final class Run {
        String runId;
        final List<ChatMessage> users = new ArrayList<>();
        final List<AssistantMessage> assistants = new ArrayList<>();
        boolean journalLoaded;
        List<ChatMessage> journal;

        AssistantMessage finalMessage() {
            for (int i = assistants.size() - 1; i >= 0; i--) {
                AssistantMessage am = assistants.get(i);
                if (isPending(am) == false && (am.hasContent() || am.hasMedia())) {
                    return am;
                }
            }
            for (int i = assistants.size() - 1; i >= 0; i--) {
                AssistantMessage am = assistants.get(i);
                if (isPending(am) == false) {
                    return am;
                }
            }
            return null;
        }

        AssistantMessage lastAssistant() {
            return assistants.isEmpty() ? null : assistants.get(assistants.size() - 1);
        }
    }

    /**
     * 按 runId 分轮；没有 runId 的旧消息按用户消息的边界分轮
     */
    static List<Run> group(List<ChatMessage> messages, String excludeRunId) {
        List<Run> runs = new ArrayList<>();
        Run current = null;

        for (ChatMessage msg : messages) {
            if (msg == null || msg.getRole() == ChatRole.SYSTEM) {
                continue;
            }

            String rid = runIdOf(msg);
            if (excludeRunId != null && excludeRunId.equals(rid)) {
                continue; //本轮
            }

            if (msg.getRole() == ChatRole.USER) {
                boolean newRun = current == null
                        || current.assistants.isEmpty() == false
                        || (rid != null && rid.equals(current.runId) == false);
                if (newRun) {
                    current = new Run();
                    current.runId = rid;
                    runs.add(current);
                }
                current.users.add(msg);
            } else if (msg instanceof AssistantMessage) {
                if (current == null) {
                    current = new Run();
                    current.runId = rid;
                    runs.add(current);
                }
                current.assistants.add((AssistantMessage) msg);
            }
            //主消息流里的工具消息（其它智能体写入的）不参与投影
        }

        return runs;
    }

    static String runIdOf(ChatMessage msg) {
        Object v = msg.getMetadata().get(AgentTrace.META_RUN_ID);
        return v == null ? null : String.valueOf(v);
    }

    static boolean isPending(ChatMessage msg) {
        return HistoryRecorder.KIND_PENDING.equals(msg.getMetadata().get(HistoryRecorder.META_KIND));
    }

    static String digestOf(ChatMessage msg) {
        Object v = msg.getMetadata().get(HistoryRecorder.META_DIGEST);
        return v == null ? null : String.valueOf(v);
    }

    private Replay capability(Run run) {
        AssistantMessage fin = run.finalMessage();
        if (fin == null) {
            return Replay.FINAL;
        }
        if (journal != null && journalTokens(run) > 0) {
            return Replay.FULL;
        }
        String digest = digestOf(fin);
        if (digest != null && digest.isEmpty() == false) {
            return Replay.DIGEST;
        }
        return Replay.FINAL;
    }

    // ---------------- 投影 ----------------

    /**
     * 一轮按某档投影（level 不为 DROP）
     */
    private List<ChatMessage> project(Run run, Replay level) {
        List<ChatMessage> out = new ArrayList<>(run.users);

        AssistantMessage fin = run.finalMessage();
        if (fin == null) {
            //只有挂起占位（或什么都没有）：与旧行为一致，保留最后一条助手文本
            AssistantMessage last = run.lastAssistant();
            if (last != null) {
                out.add(finalOf(last, null));
            }
            return out;
        }

        final boolean interrupted = HistoryRecorder.isInterrupted(fin);

        if (level == Replay.FULL || level == Replay.TRIMMED) {
            List<ChatMessage> process = journalOf(run, level == Replay.TRIMMED);
            if (process != null) {
                out.addAll(process);
                if (interrupted) {
                    addInterrupted(out, fin, null);
                } else {
                    out.add(finalOf(fin, null));
                }
                return out;
            }

            //日志缺失或不可安全回放：降档
            level = digestOf(fin) == null ? Replay.FINAL : Replay.DIGEST;
        }

        String digest = level == Replay.DIGEST ? digestOf(fin) : null;
        if (interrupted) {
            addInterrupted(out, fin, digest);
        } else {
            out.add(finalOf(fin, digest));
        }
        return out;
    }

    /**
     * 被中断一轮的收尾：不回放取消文案；有半截文本（或工具记录）时作为助手消息保留，最后补一条中断标记
     */
    private static void addInterrupted(List<ChatMessage> out, AssistantMessage fin, String digest) {
        boolean partial = HistoryRecorder.isPartial(fin);
        boolean hasDigest = digest != null && digest.isEmpty() == false;
        if (partial || hasDigest) {
            ChatMessage msg = finalOf(fin, digest, partial == false);
            if (msg.getContent() != null && msg.getContent().trim().isEmpty() == false) {
                out.add(msg);
            }
        }
        out.add(HistoryRecorder.interruptedMarker(fin));
    }

    /**
     * 历史里的最终答复：只保留文本与媒体，保留原始 runId（界面按它区分往轮与本轮）
     */
    private static ChatMessage finalOf(AssistantMessage src, String digest) {
        return finalOf(src, digest, false);
    }

    /**
     * @param dropText 不要原正文（被中断一轮的取消文案）
     */
    private static ChatMessage finalOf(AssistantMessage src, String digest, boolean dropText) {
        String text = (dropText || src.getText() == null) ? "" : src.getText();
        if (digest != null && digest.isEmpty() == false) {
            //旧行为保持逐字节不变（前缀缓存）；只有丢弃正文时才不带空行前缀
            text = (dropText ? "" : text + "\n\n") + DIGEST_OPEN + "\n" + digest + "\n" + DIGEST_CLOSE;
        }

        List<ContentBlock> blocks = null;
        if (src.getBlocks() != null && src.getBlocks().isEmpty() == false) {
            blocks = new ArrayList<>();
            for (ContentBlock block : src.getBlocks()) {
                if (block != null && !(block instanceof TextBlock)) {
                    blocks.add(block);
                }
            }
            if (blocks.isEmpty()) {
                blocks = null;
            } else if (text.isEmpty() == false) {
                blocks.add(0, TextBlock.of(text));
            }
        }

        AssistantMessage msg = new AssistantMessage(text, "", null, blocks);
        copyMeta(src, msg);
        return msg;
    }

    /**
     * 校验并清洗一轮的旁路日志；不能安全回放时返回 null
     */
    private List<ChatMessage> replayable(List<ChatMessage> batches, boolean trimmed) {
        if (batches == null || batches.isEmpty()) {
            return null;
        }

        String style = ctx.getStyle();
        List<ChatMessage> out = new ArrayList<>(batches.size());
        Set<String> pendingIds = new LinkedHashSet<>();

        for (ChatMessage msg : batches) {
            Object msgStyle = msg.getMetadata().get(HistoryRecorder.META_STYLE);
            if (style != null && msgStyle != null && style.equals(String.valueOf(msgStyle)) == false) {
                return null; //工具调用风格变了
            }

            if (msg instanceof AssistantMessage) {
                if (pendingIds.isEmpty() == false) {
                    return null; //上一批调用缺结果
                }

                AssistantMessage am = (AssistantMessage) msg;
                List<ToolCall> calls = am.getToolCalls();
                if (calls != null) {
                    for (ToolCall call : calls) {
                        if (call.getId() == null || ctx.isToolAvailable(call.getName()) == false) {
                            return null; //工具已不在当前工具集里
                        }
                        pendingIds.add(call.getId());
                    }
                }

                AssistantMessage clean = new AssistantMessage(am.getText(), "",
                        (calls == null || calls.isEmpty()) ? null : calls, null);
                copyMeta(am, clean);
                out.add(clean);
            } else if (msg instanceof ToolMessage) {
                ToolMessage tm = (ToolMessage) msg;
                if (pendingIds.remove(tm.getToolCallId()) == false) {
                    return null; //没有对应调用的结果
                }

                ToolResult result = new ToolResult();
                result.addText(textOf(tm.getContent(), tm.getBlocks(), trimmed));
                result.setError(tm.isError());
                ToolMessage clean = new ToolMessage(result, tm.getName(), tm.getToolCallId(), false);
                copyMeta(tm, clean);
                out.add(clean);
            } else if (msg instanceof UserMessage) {
                //文本风格的 Observation
                UserMessage um = (UserMessage) msg;
                ChatMessage clean = ChatMessage.ofUser(textOf(um.getContent(), um.getBlocks(), trimmed));
                copyMeta(um, clean);
                out.add(clean);
            }
        }

        if (pendingIds.isEmpty() == false || out.isEmpty()) {
            return null;
        }

        return out;
    }

    private String textOf(String content, List<ContentBlock> blocks, boolean trimmed) {
        String text = content == null ? "" : content;

        int max = policy.getOldToolResultMaxChars();
        if (trimmed && max > 0 && text.length() > max) {
            text = text.substring(0, max) + "\n... [truncated in history: " + (text.length() - max) + " more chars]";
        }

        int media = 0;
        if (blocks != null) {
            for (ContentBlock block : blocks) {
                if (block != null && !(block instanceof TextBlock)) {
                    media++;
                }
            }
        }
        if (media > 0) {
            text = text + (text.isEmpty() ? "" : "\n") + "[" + media + " media omitted from history]";
        }

        return text;
    }

    /**
     * 复制元数据（不含初心标记；保留原始 runId，界面按它区分往轮与本轮）
     */
    private static void copyMeta(ChatMessage src, ChatMessage dst) {
        if (src.getMetadata().isEmpty() == false) {
            for (Map.Entry<String, Object> kv : src.getMetadata().entrySet()) {
                if (AgentTrace.META_FIRST.equals(kv.getKey())) {
                    continue;
                }
                dst.addMetadata(kv.getKey(), kv.getValue());
            }
        }
    }
}
