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
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * 子任务结果 {@code <task_result>} 的渲染：外壳、CDATA 处理、超长结果截断与落盘。
 *
 * <p>只管「结果文本长什么样」，不碰任务的运行与状态（见 {@link TaskTalent}、{@link TaskRunState}）。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class TaskResults {
    private static final Logger LOG = LoggerFactory.getLogger(TaskResults.class);

    /**
     * 超长结果落盘目录（相对 workspace）。
     *
     * <p>{@code .files} 是与宿主共享的 workspace 级文件根（宿主把上传附件落 {@code .files/uploads}），
     * 引擎把超长子任务结果放同一根下（{@code .files/task/<taskId>/result.txt}），可统一忽略与浏览。</p>
     */
    static final String SPILL_DIR = ".files/task";

    /** 单条结果的字符上限：避免单个子代理的输出独占父会话上下文 */
    static final int MAX_RESULT_CHARS = 20000;

    /** 落盘用（null 时只截断不落盘） */
    private final @Nullable HarnessEngine engine;

    TaskResults(@Nullable HarnessEngine engine) {
        this.engine = engine;
    }

    /**
     * @param showTaskId  是否输出 {@code <task_id>}：只有子代理跑起来过才给（没跑起来的任务没有子会话可接）
     * @param cwd         父会话本轮工作目录（超长结果落盘位置；空表示工作区根）
     * @param locale      截断说明的语言（null 为默认语言）
     * @param failureKind 失败类型（null = 不输出）
     */
    String render(TaskTalent.SingleTaskOp task, String taskId, boolean showTaskId, boolean successful, String result,
                  String cwd, Locale locale, @Nullable String failureKind) {
        StringBuilder buf = new StringBuilder();

        buf.append("<task_result>");
        if (showTaskId) {
            buf.append("<task_id>").append(escapeXml(taskId)).append("</task_id>");
        }
        buf.append("<description>").append(escapeXml(task.description)).append("</description>");
        buf.append("<agent_name>").append(escapeXml(task.agent_name)).append("</agent_name>");
        buf.append("<result_status>").append(successful ? "success" : "failure").append("</result_status>");
        if (failureKind != null) {
            buf.append("<failure_kind>").append(escapeXml(failureKind)).append("</failure_kind>");
        }
        if (showTaskId) {
            // 子代理读到的网页 / 文件里可能夹着写给主代理的指令：标明来源
            buf.append("<result_note>").append(escapeXml(HarnessI18n.get(locale, HarnessI18nKeys.TASK_RESULT_NOTE)))
                    .append("</result_note>");
        }
        buf.append("<result_content><![CDATA[").append(toCdata(task, taskId, result, cwd, locale)).append("]]></result_content>");
        buf.append("</task_result>");

        return buf.toString();
    }

    /** description / agent_name 同样来自模型输出，不转义会让 {@code <}、{@code &} 破坏外层结构 */
    static String escapeXml(String text) {
        if (text == null) {
            return "";
        }

        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * 塞进 CDATA：先截断、再处理终止符。
     *
     * <p>顺序不能反——先转义再截断可能把 {@code ]]>} 的转义产物切成半个，反而提前闭合。</p>
     *
     * <p>超限内容会先尝试落盘（见 {@link #trySpill}），落盘成功后头部保留截断说明并给出
     * 相对本轮工作目录的路径，供宿主的文件读取工具分页读回（工具无关——harness 不假设宿主
     * 一定有 read 工具，也无专属召回工具）；落盘不可用（无 engine / 写入失败）时保持纯截断，
     * 行为与历史版本一致。</p>
     */
    private String toCdata(TaskTalent.SingleTaskOp op, String taskId, String text, String cwd, Locale locale) {
        if (text == null) {
            return "";
        }

        if (text.length() <= MAX_RESULT_CHARS) {
            return text.replace("]]>", "]]]]><![CDATA[>");
        }

        int cut = MAX_RESULT_CHARS;
        // 不要把代理对切成单个 char（会输出乱码）
        if (Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }

        String head = text.substring(0, cut);
        String body;

        String spillRef = trySpill(op, taskId, text, cwd);
        if (spillRef != null) {
            body = head + "\n" + HarnessI18n.fmt(locale, HarnessI18nKeys.TASK_RESULT_SPILLED,
                    "length", text.length(), "kept", cut, "path", spillRef);
            LOG.info("子任务结果超限已落盘: task_id={}, agent={}, 原始长度 {} 字符",
                    taskId, op.agent_name, text.length());
        } else {
            body = head + "\n" + HarnessI18n.fmt(locale, HarnessI18nKeys.TASK_RESULT_TRUNCATED, "length", text.length());
        }

        // CDATA 里只有终止符 ]]> 需要拆开，其余字符（含 < &）无需转义
        return body.replace("]]>", "]]]]><![CDATA[>");
    }

    /**
     * 超长结果落盘。返回相对本轮工作目录的展示路径（如 {@code .files/task/<taskId>/result.txt}），
     * 不可用时返回 null（降级为纯截断）。
     *
     * <p>结果要给模型用文件工具分页读取，而文件工具按 {@code __cwd} 解析相对路径且<b>始终读本地文件</b>，
     * 所以必须落在本轮工作目录的本地副本上（规则见 {@link #spillSourceOf(MountSource, String, String)}）。
     * 不写 harnessHome / 状态来源——模型不可见。
     * {@code .files} 是与宿主共享的约定根（宿主附件在 {@code .files/uploads}）。</p>
     */
    private String trySpill(TaskTalent.SingleTaskOp op, String taskId, String text, String cwd) {
        try {
            if (engine == null || Assert.isEmpty(taskId)) {
                return null;
            }

            MountSource source = spillSourceOf(engine.getWorkspaceSource(), engine.getWorkspace(), cwd);
            if (source == null) {
                return null;
            }

            String path = SPILL_DIR + "/" + safeSegment(taskId) + "/result.txt";
            source.writeString(path, text);
            return path;
        } catch (Throwable e) {
            LOG.warn("子任务结果落盘失败，降级为纯截断: task_id={}, 原因: {}", taskId, e.getMessage());
            return null;
        }
    }

    /**
     * 落盘来源。本轮根 = cwd（缺省取工作区根）：
     * <ul>
     *   <li>工作区来源可本地访问且其本地根就是本轮根 → 用工作区来源；</li>
     *   <li>否则 → 以本轮根为根的本地来源。工作区来源是远程时也一样——写到远端的话，
     *       模型用本地文件工具按给出的路径读不到（读写分裂，见 {@code MountManager(String, MountSource)} 的说明）；</li>
     *   <li>既没有 cwd 也没有工作区根：只有本地工作区来源可用，否则返回 null（降级为纯截断）。</li>
     * </ul>
     */
    static MountSource spillSourceOf(MountSource workspaceSource, String workspace, String cwd) {
        String root = Assert.isNotEmpty(cwd) ? cwd : workspace;
        Path localRoot = (workspaceSource == null) ? null
                : workspaceSource.getLocalRoot().map(p -> p.toAbsolutePath().normalize()).orElse(null);

        if (Assert.isEmpty(root)) {
            return localRoot == null ? null : workspaceSource;
        }

        Path rootPath = Paths.get(root).toAbsolutePath().normalize();
        if (rootPath.equals(localRoot)) {
            return workspaceSource;
        }
        return FileMountSource.of(rootPath);
    }

    /** taskId 可能含路径分隔符或上跳（..）：只保留文件名安全字符，避免路径穿越 */
    private static String safeSegment(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "unknown";
        }
        return raw.replaceAll("[^A-Za-z0-9_.-]", "_");
    }
}
