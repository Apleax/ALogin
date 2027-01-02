package xyz.apleax.agent;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 后端帧分发：skin-refresh 解析/忽略规则与 assign 兼容性；不建立网络连接
 *
 * @author Apleax
 */
class AgentClientFrameTest {
    private static final String UUID_TEXT = "069a79f4-44e9-4726-a5be-fca90e38aaf5";
    private static final String FAILURE_PREFIX = "处理皮肤刷新失败: ";

    private static final class Recorder {
        final List<String> logs = new ArrayList<>();
        final List<String> assigned = new ArrayList<>();
        final List<SkinRefresh> refreshes = new ArrayList<>();
        final AgentClient client = new AgentClient("wss://backend.invalid/ws/agent", Map.of(),
                logs::add, assigned::add, refreshes::add);
    }

    private static String frame(String type, Object data) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", type);
        root.put("data", data);
        return new Gson().toJson(root);
    }

    private static String skinRefreshFrame(String uuid, String value, String signature) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("playerUuid", uuid);
        data.put("value", value);
        data.put("signature", signature);
        return frame("skin-refresh", data);
    }

    private static String validFrame() {
        return skinRefreshFrame(UUID_TEXT, "value-abc", "signature-def");
    }

    private static String assignFrame() {
        return "{\"type\":\"assign\",\"data\":{\"serverId\":\"srv-abc12345\"}}";
    }

    @Test
    void deliversValidSkinRefresh() {
        Recorder recorder = new Recorder();

        recorder.client.handleText(validFrame());

        assertEquals(1, recorder.refreshes.size());
        SkinRefresh refresh = recorder.refreshes.get(0);
        assertEquals(UUID.fromString(UUID_TEXT), refresh.playerUuid());
        assertEquals("value-abc", refresh.value());
        assertEquals("signature-def", refresh.signature());
        assertTrue(recorder.assigned.isEmpty());
        assertTrue(recorder.logs.isEmpty());
    }

    @Test
    void ignoresUnknownFrameTypes() {
        Recorder recorder = new Recorder();

        recorder.client.handleText(frame("something-else", Map.of(
                "playerUuid", UUID_TEXT, "value", "value-abc", "signature", "signature-def")));

        assertTrue(recorder.refreshes.isEmpty());
        assertTrue(recorder.assigned.isEmpty());
        assertTrue(recorder.logs.isEmpty());
    }

    @Test
    void silentlyIgnoresInvalidSkinRefreshFields() {
        Recorder recorder = new Recorder();
        List<String> frames = List.of(
                "{\"type\":\"skin-refresh\",\"data\":{\"playerUuid\":\"" + UUID_TEXT + "\",\"value\":\"value-abc\"}}",
                "{\"type\":\"skin-refresh\",\"data\":{\"playerUuid\":\"" + UUID_TEXT + "\",\"signature\":\"signature-def\"}}",
                skinRefreshFrame(UUID_TEXT, "", "signature-def"),
                skinRefreshFrame(UUID_TEXT, "value-abc", "   "),
                skinRefreshFrame("not-a-uuid", "value-abc", "signature-def"),
                skinRefreshFrame(UUID_TEXT, "v".repeat(SkinRefresh.MAX_VALUE_LENGTH + 1), "signature-def"),
                skinRefreshFrame(UUID_TEXT, "value-abc", "s".repeat(SkinRefresh.MAX_SIGNATURE_LENGTH + 1)),
                "{\"type\":\"skin-refresh\",\"data\":\"not-an-object\"}",
                "{\"type\":\"skin-refresh\",\"data\":{\"playerUuid\":\"" + UUID_TEXT + "\",\"value\":123,\"signature\":\"signature-def\"}}");

        for (String frame : frames) {
            recorder.client.handleText(frame);
        }

        assertTrue(recorder.refreshes.isEmpty());
        assertTrue(recorder.assigned.isEmpty());
        assertTrue(recorder.logs.isEmpty());
    }

    @Test
    void acceptsMaximumSizedValidFrame() {
        Recorder recorder = new Recorder();
        String value = "v".repeat(SkinRefresh.MAX_VALUE_LENGTH);
        String signature = "s".repeat(SkinRefresh.MAX_SIGNATURE_LENGTH);
        String frame = skinRefreshFrame(UUID_TEXT, value, signature);
        assertTrue(frame.length() <= SkinRefresh.MAX_FRAME_LENGTH,
                "frame " + frame.length() + " should fit in " + SkinRefresh.MAX_FRAME_LENGTH);

        recorder.client.handleText(frame);

        assertEquals(1, recorder.refreshes.size());
        assertEquals(value, recorder.refreshes.get(0).value());
        assertEquals(signature, recorder.refreshes.get(0).signature());
        assertTrue(recorder.logs.isEmpty());
    }

    @Test
    void ignoresOversizedFrameWithoutLeakingContent() {
        Recorder recorder = new Recorder();
        String secret = "SECRET-TEXTURE-VALUE-" + "A".repeat(SkinRefresh.MAX_FRAME_LENGTH);
        String frame = skinRefreshFrame(UUID_TEXT, secret, "signature-def");
        assertTrue(frame.length() > SkinRefresh.MAX_FRAME_LENGTH);

        recorder.client.handleText(frame);

        assertTrue(recorder.refreshes.isEmpty());
        assertTrue(recorder.assigned.isEmpty());
        assertEquals(List.of("忽略超长后端帧"), recorder.logs);
        assertFalse(String.join("\n", recorder.logs).contains("SECRET-TEXTURE-VALUE"));
    }

    @Test
    void malformedJsonIsLoggedWithoutFrameContent() {
        Recorder recorder = new Recorder();

        recorder.client.handleText("{\"type\":\"skin-refresh\",\"data\":{\"value\":\"SECRET-TEXTURE-VALUE");

        assertTrue(recorder.refreshes.isEmpty());
        assertTrue(recorder.assigned.isEmpty());
        assertEquals(1, recorder.logs.size());
        assertTrue(recorder.logs.get(0).startsWith("无法解析后端帧: "));
        assertTrue(recorder.logs.get(0).contains("JsonSyntaxException"));
        assertFalse(recorder.logs.get(0).contains("SECRET-TEXTURE-VALUE"));
    }

    @Test
    void blankOrNullJsonIsIgnored() {
        Recorder recorder = new Recorder();

        assertDoesNotThrow(() -> {
            recorder.client.handleText("");
            recorder.client.handleText("null");
        });

        assertTrue(recorder.refreshes.isEmpty());
        assertTrue(recorder.assigned.isEmpty());
    }

    @Test
    void assignStillWorksAndIsUnaffectedBySkinRefreshFrames() {
        Recorder recorder = new Recorder();

        recorder.client.handleText(validFrame());
        recorder.client.handleText("{\"type\":\"skin-refresh\",\"data\":{\"value\":\"SECRET\"}}");
        recorder.client.handleText(assignFrame());
        recorder.client.handleText(validFrame());

        assertEquals(List.of("srv-abc12345"), recorder.assigned);
        assertEquals(2, recorder.refreshes.size());
        assertTrue(recorder.logs.stream().anyMatch(line -> line.contains("srv-abc12345")));
    }

    @Test
    void callbackFailureIsIsolatedAndSanitized() {
        List<String> logs = new ArrayList<>();
        List<String> assigned = new ArrayList<>();
        AgentClient client = new AgentClient("wss://backend.invalid/ws/agent", Map.of(), logs::add, assigned::add,
                refresh -> {
                    throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                });

        client.handleText(validFrame());
        client.handleText(assignFrame());

        assertEquals(List.of("srv-abc12345"), assigned);
        assertTrue(logs.stream().anyMatch(line -> line.equals(FAILURE_PREFIX + "IllegalStateException")));
        assertFalse(String.join("\n", logs).contains("SECRET-TEXTURE-VALUE"));
    }
}
