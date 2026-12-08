package features.ai.mcp.modern;

import io.modelcontextprotocol.modern.client.transport.ModernHeaderMirror;
import io.modelcontextprotocol.modern.server.transport.McpHeaderDecoder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mcp-Name / Mcp-Param-* 头值编码测试（与服务端解码器往返一致）
 *
 * @author noear
 * @since 4.3
 */
public class ModernHeaderMirrorTest {
    @Test
    public void plain_value_is_kept() {
        assertEquals("getWeather", ModernHeaderMirror.encodeValue("getWeather"));
        assertEquals("config://app-version", ModernHeaderMirror.encodeValue("config://app-version"));
    }

    @Test
    public void non_ascii_is_base64() {
        String encoded = ModernHeaderMirror.encodeValue("weather://cities/杭州");
        assertTrue(encoded.startsWith("=?base64?"), encoded);
        assertEquals("weather://cities/杭州", McpHeaderDecoder.decodeValue(encoded));
    }

    @Test
    public void edge_values_roundtrip() {
        String[] values = {"", " lead", "trail ", "=?base64?abc?=", "a\tb", "换行\n"};

        for (String v : values) {
            String encoded = ModernHeaderMirror.encodeValue(v);
            assertTrue(encoded.startsWith("=?base64?") || v.equals(encoded), v);
            assertEquals(v, McpHeaderDecoder.decodeValue(encoded), v);
        }
    }
}
