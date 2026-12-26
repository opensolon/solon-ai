package features.ai.core;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.Document;
import org.noear.solon.ai.rag.splitter.TokenSizeTextSplitter;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

public class TokenSizeTextSplitterTest {
    private static void assertNothingLost(String text, int chunkSize, int minChunkSizeChars) {
        List<Document> docs = new TokenSizeTextSplitter(chunkSize, minChunkSizeChars, 0, 10000, true)
                .split(Collections.singletonList(new Document(text)));

        assertTrue(docs.size() > 1);
        String joined = docs.stream().map(Document::getContent).collect(Collectors.joining());
        assertEquals(text.replaceAll("\\s+", ""), joined.replaceAll("\\s+", ""));
    }

    @Test
    public void chineseText() {
        String text = "";
        for (int i = 0; i < 60; i++) {
            text += "第" + i + "段：鳄鱼与麒麟在鄱阳湖畔翩翩起舞，饕餮盛宴😀随即开始。";
        }

        for (int chunkSize = 20; chunkSize < 40; chunkSize++) {
            assertNothingLost(text, chunkSize, 300);
        }
    }

    @Test
    public void punctuationInsideToken() {
        String text = "";
        for (int i = 0; i < 80; i++) {
            text += "Step " + i + " is done...\n\nReally?! Yes!!! See http://example.com/a.b.c for v1." + i + ".\n\n\n";
        }

        for (int chunkSize = 20; chunkSize < 40; chunkSize++) {
            assertNothingLost(text, chunkSize, 10);
        }
    }
}
