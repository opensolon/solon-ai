package org.noear.solon.ai.agent.react.task;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.tool.ToolResult;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 执行中被停止的工具结果：附上「结果未知」说明时，原结果的元数据必须保留
 * （宿主靠它关联结果，如子任务索引；丢了会把已启动的子任务当成没启动）
 */
public class ActionTaskInterruptedResultTest {

    @Test
    public void errorResultKeepsMetasAndText() {
        ToolResult src = ToolResult.error("<task_id>task-1</task_id>");
        List<Object> index = Collections.singletonList(Collections.singletonMap("taskId", "task-1"));
        src.metas().put("_subtasks", index);

        ToolResult out = ActionTask.interruptedResult(src);

        assertTrue(out.isError());
        assertTrue(out.getContent().startsWith("<task_id>task-1</task_id>"));
        assertTrue(out.getContent().endsWith(ActionTask.TOOL_INTERRUPTED));
        assertEquals(index, out.metas().get("_subtasks"));

        // 写进工作记忆的工具消息同样带着它
        ToolMessage msg = ChatMessage.ofTool(out, "task", "call-1", false);
        assertEquals(index, msg.getMetadataAs("_subtasks"));
    }

    @Test
    public void successResultIsReturnedAsIs() {
        ToolResult src = ToolResult.success("ok");
        src.metas().put("k", "v");

        assertSame(src, ActionTask.interruptedResult(src));
    }

    @Test
    public void nullResultBecomesInterruptedError() {
        ToolResult out = ActionTask.interruptedResult(null);

        assertTrue(out.isError());
        assertEquals(ActionTask.TOOL_INTERRUPTED, out.getContent());
        assertTrue(out.metas().isEmpty());
    }
}
