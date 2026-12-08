package features.ai.talents.memory.extract;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.talents.memory.extract.MemoryExtraction;

import java.util.Collections;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台提取策略：工具沙箱与提示词里的清单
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
        String prompt = new MemoryExtraction(store).buildPrompt(
                Collections.singletonList(ChatMessage.ofUser("记住：回答要简短一些")), Locale.ENGLISH);
        assertTrue(prompt.contains("- [user] @workspace-memory/a.md ("), prompt);
        assertTrue(prompt.contains("`@user-memory/`, `@workspace-memory/`"), prompt);

        String list = MemoryExtraction.formatManifest(store.scanManifest(MemoryScope.WORKSPACE));
        assertTrue(list.endsWith(": 第一条"), list);
    }
}
