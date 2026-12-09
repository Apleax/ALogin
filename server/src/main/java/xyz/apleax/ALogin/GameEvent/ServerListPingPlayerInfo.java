package xyz.apleax.ALogin.GameEvent;

import net.minestom.server.ping.Status;
import xyz.apleax.ALogin.POJO.ServerView;

import java.util.List;

/**
 * 登录服 ping 的玩家信息解析：代理上报优先，取不到时回退登录服本地。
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
     * 代理可用且有在线数时用代理的在线/上限，否则回退登录服本地人数
     */
    static Status.PlayerInfo resolvePlayerInfo(List<ServerView> servers) {
        Status.PlayerInfo proxyInfo = resolveProxyPlayerInfo(servers);
        return proxyInfo != null ? proxyInfo : Status.PlayerInfo.onlineCount();
    }

    /**
     * 同上，本地兜底由调用方传入，便于不启动 Minestom 的单测
     */
    static Status.PlayerInfo resolvePlayerInfo(List<ServerView> servers, Status.PlayerInfo localFallback) {
        Status.PlayerInfo proxyInfo = resolveProxyPlayerInfo(servers);
        return proxyInfo != null ? proxyInfo : localFallback;
    }

    /**
     * 代理可用且有在线数时返回其 (online, max)，否则返回 {@code null}
     */
    private static Status.PlayerInfo resolveProxyPlayerInfo(List<ServerView> servers) {
        ServerView proxy = null;
        Integer backendMax = null;
        for (ServerView view : servers) {
            if (PLATFORM_PROXY.equalsIgnoreCase(view.platform())) {
                if (proxy == null && view.available()) proxy = view;
                continue;
            }
            if (backendMax == null) backendMax = view.maxPlayers();
        }
        if (proxy == null || proxy.onlinePlayers() == null) return null;
        int online = proxy.onlinePlayers();
        Integer max = proxy.maxPlayers() != null ? proxy.maxPlayers() : backendMax;
        // 协议要求 max 必填：代理与子服都没给上限时按在线数 +1 兜底
        return new Status.PlayerInfo(online, max != null ? max : (online < Integer.MAX_VALUE ? online + 1 : online));
    }
}
