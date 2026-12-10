package xyz.apleax.ALogin.GameEvent;

import net.minestom.server.ping.Status;
import xyz.apleax.ALogin.POJO.ServerView;

import java.util.List;

/**
 * 登录服 ping 的玩家信息解析：代理上报优先，在线/上限口径与网页总览一致。
 * <p>
 * 单独成类以便不启动 Minestom / Solon 就能单测（监听器类的静态初始化依赖 Solon）。
 *
 * @author Apleax
 */
final class ServerListPingPlayerInfo {
    /**
     * 代理的 platform 取值，与 {@code ServerRegistry} 一致
     */
    private static final String PLATFORM_PROXY = "velocity";

    private ServerListPingPlayerInfo() {
    }

    /**
     * 整体是否可用：代理可用且至少有一个可用子服（含空列表为不可用）
     */
    static boolean serverAvailable(List<ServerView> servers) {
        boolean proxyAvailable = false;
        boolean backendAvailable = false;
        for (ServerView view : servers) {
            if (!view.available()) continue;
            if (PLATFORM_PROXY.equalsIgnoreCase(view.platform())) proxyAvailable = true;
            else backendAvailable = true;
        }
        return proxyAvailable && backendAvailable;
    }

    /**
     * 代理可用时给出在线/上限；代理不可用或没有任何在线数时返回 {@code null}
     */
    static Status.PlayerInfo resolvePlayerInfo(List<ServerView> servers) {
        ServerView proxy = null;
        Integer backendOnline = null;
        Integer backendMax = null;
        for (ServerView view : servers) {
            if (PLATFORM_PROXY.equalsIgnoreCase(view.platform())) {
                if (proxy == null && view.available()) proxy = view;
                continue;
            }
            if (view.onlinePlayers() != null)
                backendOnline = (backendOnline == null ? 0 : backendOnline) + view.onlinePlayers();
            if (backendMax == null) backendMax = view.maxPlayers();
        }
        if (proxy == null) return null;
        Integer online = proxy.onlinePlayers() != null ? proxy.onlinePlayers() : backendOnline;
        if (online == null) return null;
        Integer max = proxy.maxPlayers() != null ? proxy.maxPlayers() : backendMax;
        // 协议要求 max 必填：代理与子服都没给上限时按在线数 +1 兜底
        return new Status.PlayerInfo(online, max != null ? max : (online < Integer.MAX_VALUE ? online + 1 : online));
    }
}
