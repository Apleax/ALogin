package xyz.apleax.ALogin.WebSocket;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.net.annotation.ServerEndpoint;
import org.noear.solon.net.websocket.WebSocket;
import org.noear.solon.net.websocket.listener.SimpleWebSocketListener;
import xyz.apleax.ALogin.Service.Agent.ServerRegistry;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务器代理的 WebSocket 入口
 *
 * @author Apleax
 */
@Slf4j
@Managed
@ServerEndpoint("/ws/agent")
public class AgentEndpoint extends SimpleWebSocketListener {
    private static final Gson GSON = new Gson();
    private static final Type FRAME_TYPE = new TypeToken<Map<String, Object>>() {
    }.getType();

    private final Map<String, WebSocket> sessions = new ConcurrentHashMap<>();

    @Inject
    ServerRegistry serverRegistry;

    @Override
    public void onMessage(WebSocket socket, String text) {
        Map<String, Object> frame = parse(text);
        if (frame == null) return;
        Map<String, Object> data = data(frame.get("data"));
        switch (String.valueOf(frame.get("type"))) {
            case "hello" -> hello(socket, data);
            case "metrics" -> {
                String serverId = socket.name();
                // 仅有当前持有该 serverId 的连接上报的指标有效
                if (serverId != null && sessions.get(serverId) == socket)
                    serverRegistry.applyMetrics(serverId, data);
            }
            default -> log.debug("忽略未知帧类型: {}", frame.get("type"));
        }
    }

    @Override
    public void onClose(WebSocket socket) {
        String serverId = socket.name();
        if (serverId == null) return;
        sessions.remove(serverId, socket);
        if (!sessions.containsKey(serverId)) serverRegistry.markOffline(serverId);
        log.info("服务器代理已断开，serverId={}", serverId);
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
        log.warn("服务器代理连接异常，remote={}, cause={}", socket.remoteAddress(), error.toString());
    }

    private void hello(WebSocket socket, Map<String, Object> data) {
        String serverId = text(data.get("serverId"));
        String token = text(data.get("token"));
        if (!serverRegistry.authorize(serverId, token)) {
            log.warn("服务器代理鉴权失败，serverId={}, remote={}", serverId, socket.remoteAddress());
            socket.close(1008, "unauthorized");
            return;
        }
        socket.nameAs(serverId);
        // 同一 serverId 重复接入时先关闭旧连接再登记
        WebSocket previous = sessions.put(serverId, socket);
        if (previous != null && previous != socket) {
            log.info("同一 serverId 重新接入，关闭旧连接，serverId={}", serverId);
            try {
                previous.close(1000, "replaced");
            } catch (RuntimeException e) {
                log.debug("关闭旧连接失败，serverId={}，原因={}", serverId, e.toString());
            }
        }
        serverRegistry.markOnline(serverId, data);
        log.info("服务器代理已接入，serverId={}, platform={}, remote={}",
                serverId, data.get("platform"), socket.remoteAddress());
    }

    private static Map<String, Object> parse(String text) {
        try {
            return GSON.fromJson(text, FRAME_TYPE);
        } catch (RuntimeException e) {
            log.warn("无法解析代理帧: {}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }
}
