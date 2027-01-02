package xyz.apleax.ALogin.WebSocket;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.Test;
import org.noear.solon.net.websocket.WebSocket;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 换肤刷新单向广播：最小字段、只发有效连接、会话归属与单连接失败隔离。
 */
class AgentChannelTest {
    private static final UUID PLAYER = UUID.fromString("7026783d-c75e-3b2f-aa1b-30a8ba84c250");

    @Test
    void broadcastSendsMinimalFrameToEveryValidSession() {
        AgentChannel channel = new AgentChannel();
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();
        channel.put("paper-1", socket(first, true, false));
        channel.put("velocity-1", socket(second, true, false));
        channel.put("offline", socket(new ArrayList<>(), false, false));

        channel.broadcastSkinRefresh(PLAYER, "value-1", "signature-1");

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        assertEquals(first.getFirst(), second.getFirst());
        Gson gson = new Gson();
        Map<String, Object> frame = gson.fromJson(first.getFirst(),
                new TypeToken<Map<String, Object>>() {
                }.getType());
        assertEquals("skin-refresh", frame.get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) frame.get("data");
        assertEquals(Map.of(
                "playerUuid", PLAYER.toString(),
                "value", "value-1",
                "signature", "signature-1"), data);
        assertEquals(2, frame.size(), "帧顶层只允许 type/data");
        assertEquals(3, data.size(), "只传目标 UUID 与纹理字段，不含回执或其它身份数据");
    }

    @Test
    void invalidBroadcastAndOfflineSessionAreIgnored() {
        AgentChannel channel = new AgentChannel();
        List<String> sent = new ArrayList<>();
        channel.put("paper-1", socket(sent, false, false));
        channel.broadcastSkinRefresh(PLAYER, "value-1", "signature-1");
        channel.broadcastSkinRefresh(null, "value-1", "signature-1");
        channel.broadcastSkinRefresh(PLAYER, " ", "signature-1");
        channel.broadcastSkinRefresh(PLAYER, "value-1", null);
        assertTrue(sent.isEmpty());
    }

    @Test
    void oneSendFailureDoesNotEscapeBroadcast() {
        AgentChannel channel = new AgentChannel();
        channel.put("paper-1", socket(new ArrayList<>(), true, true));
        assertDoesNotThrow(() -> channel.broadcastSkinRefresh(PLAYER, "value-1", "signature-1"));
    }

    @Test
    void onlyCurrentSocketOwnsServerId() {
        AgentChannel channel = new AgentChannel();
        WebSocket first = socket(new ArrayList<>(), true, false);
        WebSocket second = socket(new ArrayList<>(), true, false);
        channel.put("srv-1", first);
        assertTrue(channel.isCurrent("srv-1", first));
        assertFalse(channel.isCurrent("srv-1", second));
        assertFalse(channel.isCurrent(null, first));

        channel.put("srv-1", second);
        channel.remove("srv-1", first);
        assertTrue(channel.contains("srv-1"));
        assertTrue(channel.isCurrent("srv-1", second));
        channel.remove("srv-1", second);
        assertFalse(channel.contains("srv-1"));
    }

    private static WebSocket socket(List<String> sent, boolean valid, boolean throwing) {
        return (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(), new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "send":
                            if (args != null && args.length == 1 && args[0] instanceof String text) {
                                if (throwing) throw new IllegalStateException("send failed");
                                sent.add(text);
                            }
                            return null;
                        case "isValid":
                            return valid;
                        case "toString":
                            return "FakeWebSocket";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            Class<?> type = method.getReturnType();
                            if (type == boolean.class) return false;
                            if (type == int.class) return 0;
                            if (type == long.class) return 0L;
                            return null;
                    }
                });
    }
}
