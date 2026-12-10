package xyz.apleax.ALogin.GameEvent;

import net.minestom.server.ping.Status;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.POJO.ServerView;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ServerListPingPlayerInfo} 的代理可用判定与在线/上限解析
 */
class ServerListPingPlayerInfoTest {

    @Test
    void serverAvailableWhenProxyAndBackendAvailable() {
        assertTrue(ServerListPingPlayerInfo.serverAvailable(List.of(
                view("velocity", true, 12, 500),
                view("paper", true, 3, 20))));
    }

    @Test
    void serverUnavailableWhenProxyUnavailable() {
        assertFalse(ServerListPingPlayerInfo.serverAvailable(List.of(
                view("velocity", false, null, 500),
                view("paper", true, 3, 20))));
    }

    @Test
    void serverUnavailableWhenAllBackendsUnavailable() {
        assertFalse(ServerListPingPlayerInfo.serverAvailable(List.of(
                view("velocity", true, 12, 500),
                view("paper", false, null, 20),
                view("paper", false, null, 30))));
    }

    @Test
    void serverUnavailableForEmptyList() {
        assertFalse(ServerListPingPlayerInfo.serverAvailable(List.of()));
    }

    @Test
    void serverAvailableMatchesPlatformCaseInsensitively() {
        assertTrue(ServerListPingPlayerInfo.serverAvailable(List.of(
                view("Velocity", true, 1, 100),
                view("paper", true, 1, 100))));
    }

    @Test
    void proxyOnlineWinsWithProxyMax() {
        assertEquals(new Status.PlayerInfo(12, 500), ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", true, 12, 500),
                view("paper", true, 3, 20))));
    }

    @Test
    void proxyWithoutOnlineSumsBackends() {
        assertEquals(new Status.PlayerInfo(7, 500), ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", true, null, 500),
                view("paper", true, 2, 20),
                view("paper", true, 5, 30),
                view("paper", true, null, 10))));
    }

    @Test
    void unavailableProxyReturnsNull() {
        assertNull(ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", false, null, 500),
                view("paper", false, null, 20))));
    }

    @Test
    void proxyWithoutMaxUsesFirstBackendMax() {
        assertEquals(new Status.PlayerInfo(7, 30), ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", true, 7, null),
                view("paper", true, 2, null),
                view("paper", true, 5, 30))));
    }

    @Test
    void noMaxAnywhereFallsBackToOnlinePlusOne() {
        assertEquals(new Status.PlayerInfo(7, 8), ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", true, 7, null),
                view("paper", true, 2, null))));
    }

    @Test
    void noOnlineAnywhereReturnsNull() {
        assertNull(ServerListPingPlayerInfo.resolvePlayerInfo(List.of(
                view("velocity", true, null, 500),
                view("paper", true, null, 20))));
    }

    @Test
    void emptyListReturnsNull() {
        assertNull(ServerListPingPlayerInfo.resolvePlayerInfo(List.of()));
    }

    private static ServerView view(String platform, boolean available, Integer onlinePlayers, Integer maxPlayers) {
        return new ServerView(platform + "-1", platform, platform, "1.21.11",
                available, available ? null : "heartbeat-timeout",
                System.currentTimeMillis(), onlinePlayers, maxPlayers, null, null);
    }
}
