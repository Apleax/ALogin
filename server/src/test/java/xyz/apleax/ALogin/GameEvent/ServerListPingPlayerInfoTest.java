package xyz.apleax.ALogin.GameEvent;

import net.minestom.server.ping.Status;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.POJO.ServerView;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ServerListPingPlayerInfo} 的代理优先与本地回退规则
 */
class ServerListPingPlayerInfoTest {
    private static final Status.PlayerInfo LOCAL = new Status.PlayerInfo(3, 4);

    @Test
    void proxyWithMaxWins() {
        List<ServerView> servers = List.of(
                view("velocity", true, 12, 500),
                view("paper", true, 3, 20));

        assertEquals(new Status.PlayerInfo(12, 500),
                ServerListPingPlayerInfo.resolvePlayerInfo(servers, LOCAL));
    }

    @Test
    void proxyWithoutMaxUsesFirstBackendMax() {
        List<ServerView> servers = List.of(
                view("velocity", true, 7, null),
                view("paper", true, 2, null),
                view("paper", true, 5, 30));

        assertEquals(new Status.PlayerInfo(7, 30),
                ServerListPingPlayerInfo.resolvePlayerInfo(servers, LOCAL));
    }

    @Test
    void proxyWithoutAnyMaxFallsBackToOnlinePlusOne() {
        List<ServerView> servers = List.of(
                view("velocity", true, 7, null),
                view("paper", true, 2, null));

        assertEquals(new Status.PlayerInfo(7, 8),
                ServerListPingPlayerInfo.resolvePlayerInfo(servers, LOCAL));
    }

    @Test
    void unavailableProxyFallsBackToLocal() {
        List<ServerView> servers = List.of(
                view("velocity", false, null, 500),
                view("paper", false, null, 20));

        assertEquals(LOCAL, ServerListPingPlayerInfo.resolvePlayerInfo(servers, LOCAL));
    }

    @Test
    void proxyWithoutOnlineCountFallsBackToLocal() {
        List<ServerView> servers = List.of(view("velocity", true, null, 500));

        assertEquals(LOCAL, ServerListPingPlayerInfo.resolvePlayerInfo(servers, LOCAL));
    }

    @Test
    void emptyListFallsBackToLocal() {
        assertEquals(LOCAL, ServerListPingPlayerInfo.resolvePlayerInfo(List.of(), LOCAL));
    }

    private static ServerView view(String platform, boolean available, Integer onlinePlayers, Integer maxPlayers) {
        return new ServerView(platform + "-1", platform, platform, "1.21.11",
                available, available ? null : "heartbeat-timeout",
                System.currentTimeMillis(), onlinePlayers, maxPlayers, null, null);
    }
}
