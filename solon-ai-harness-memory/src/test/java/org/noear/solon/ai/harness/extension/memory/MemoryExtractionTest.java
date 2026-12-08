package org.noear.solon.ai.harness.extension.memory;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台提取策略：工具沙箱、提示词（接在主会话上下文后面）、有效发言判定
 */
public class MemoryExtractionTest {

    @Test
    public void callGuard() {
        MemoryExtraction extraction = new MemoryExtraction(new MemoryStore(new InMemoryMountSource(), null));
        Locale en = Locale.ENGLISH;
        assertNull(extraction.checkCall("write", "@workspace-memory/a.md", en));
        assertNull(extraction.checkCall("rm", "@workspace-memory/a.md", en));
        assertNull(extraction.checkCall("glob", "@workspace-memory", en));
        assertNotNull(extraction.checkCall("write", "@user-memory/a.md", en), "未启用的作用域");
        assertNotNull(extraction.checkCall("write", "src/a.md", en));
        assertNotNull(extraction.checkCall("read", "@workspace-memory/../x", en));
        assertNotNull(extraction.checkCall("bash", "@workspace-memory/a.md", en));
        assertNotNull(extraction.checkCall("grep", null, en));
    }

    @Test
    public void promptListsManifestOfEnabledScopes() throws Exception {
        InMemoryMountSource ws = new InMemoryMountSource();
        ws.writeString("a.md", "---\nname: alpha\ndescription: 第一条\nmetadata:\n  type: user\n---\n正文 A\n");
        MemoryStore store = new MemoryStore(ws, new InMemoryMountSource());
        String prompt = new MemoryExtraction(store).buildPrompt(3, Locale.ENGLISH);
        assertTrue(prompt.contains("most recent ~3 messages above"), prompt);
        assertTrue(prompt.contains("- [user] @workspace-memory/a.md ("), prompt);
        assertTrue(prompt.contains("`@user-memory/`, `@workspace-memory/`"), prompt);

        String list = MemoryExtraction.formatManifest(store.scanManifest(MemoryScope.WORKSPACE));
        assertTrue(list.endsWith(": 第一条"), list);
    }

    @Test
    public void proseSkipsInjectedAndCountsWords() {
        ChatMessage injected = ChatMessage.ofUser("项目规范 AGENTS.md 全文 很长很长");
        injected.addMetadata("source", "project_rules");
        List<ChatMessage> msgs = Arrays.asList(injected, ChatMessage.ofUser("ok"), ChatMessage.ofAssistant("回答"));
        assertFalse(MemoryExtraction.hasUserProse(msgs), "注入消息不算用户发言");
        assertEquals(2, MemoryExtraction.countVisible(msgs), "注入消息不计数");

        assertFalse(MemoryExtraction.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用八"))));
        assertFalse(MemoryExtraction.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用Java8"))), "中文按字、拉丁按词：3 个");
        assertTrue(MemoryExtraction.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用 Java 8 吧"))));
    }
}
