package xyz.apleax.ALogin.WebSocket;

import com.google.gson.Gson;
import org.noear.solon.annotation.Managed;
import org.noear.solon.net.websocket.WebSocket;
import xyz.apleax.ALogin.Service.Agent.SkinRefreshBroadcaster;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 已认证服务器 agent 的当前连接表；换肤刷新只向这些连接单向广播
 *
 * @author Apleax
 */
@Managed
public class AgentChannel implements SkinRefreshBroadcaster {
    private static final Gson GSON = new Gson();
    private final Map<String, WebSocket> sessions = new ConcurrentHashMap<>();

    public WebSocket get(String serverId) {
        return sessions.get(serverId);
    }

    public void put(String serverId, WebSocket socket) {
        sessions.put(serverId, socket);
    }

    public void remove(String serverId, WebSocket socket) {
        sessions.remove(serverId, socket);
    }

    public boolean contains(String serverId) {
        return sessions.containsKey(serverId);
    }

    /**
     * 仅当前持有该 serverId 的连接可以上报指标
     */
    public boolean isCurrent(String serverId, WebSocket socket) {
        return serverId != null && sessions.get(serverId) == socket;
    }

    @Override
    public void broadcastSkinRefresh(UUID playerUuid, String value, String signature) {
        if (playerUuid == null || value == null || value.isBlank() || signature == null || signature.isBlank())
            return;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("playerUuid", playerUuid.toString());
        data.put("value", value);
        data.put("signature", signature);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "skin-refresh");
        frame.put("data", data);
        String json = GSON.toJson(frame);
        for (WebSocket socket : sessions.values()) {
            if (socket == null || !socket.isValid()) continue;
            try {
                socket.send(json);
            } catch (RuntimeException ignored) {
                // 单向通知，单条连接失败不影响其它服务器，也不回传刷新结果
            }
        }
    }
}
