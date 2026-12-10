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
import xyz.apleax.ALogin.Util.AgentIds;

import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
    /**
     * 冲突连接未自行断开时的强制关闭等待时间（秒）
     */
    private static final long DUPLICATE_CLOSE_SECONDS = 5L;

    private final Map<String, WebSocket> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ALoginAgentAssign");
        thread.setDaemon(true);
        return thread;
    });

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
        WebSocket previous = sessions.get(serverId);
        // 同一 serverId 的活跃连接优先：旧连接保持，新连接改发新 id
        if (previous != null && previous != socket && previous.isValid()) {
            String assigned = AgentIds.newServerId(sessions::containsKey);
            assign(socket, assigned);
            log.info("serverId 已被占用，下发新 id，serverId={}, assigned={}, remote={}",
                    serverId, assigned, socket.remoteAddress());
            closeLater(socket);
            return;
        }
        socket.nameAs(serverId);
        sessions.put(serverId, socket);
        serverRegistry.markOnline(serverId, data);
        log.info("服务器代理已接入，serverId={}, platform={}, remote={}",
                serverId, data.get("platform"), socket.remoteAddress());
    }

    /**
     * 下发重新分配的 serverId
     */
    private static void assign(WebSocket socket, String serverId) {
        Map<String, Object> assignData = new LinkedHashMap<>();
        assignData.put("serverId", serverId);
        assignData.put("reason", "duplicate");
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "assign");
        frame.put("data", assignData);
        socket.send(GSON.toJson(frame));
    }

    /**
     * 冲突连接不登记，5 秒仍未断开则强制关闭
     */
    private void closeLater(WebSocket socket) {
        scheduler.schedule(() -> {
            try {
                if (socket.isValid()) socket.close(1000, "duplicate");
            } catch (RuntimeException e) {
                log.debug("冲突连接关闭失败，原因={}", e.toString());
            }
        }, DUPLICATE_CLOSE_SECONDS, TimeUnit.SECONDS);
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
