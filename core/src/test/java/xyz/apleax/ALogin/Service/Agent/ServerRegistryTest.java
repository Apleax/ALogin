package xyz.apleax.ALogin.Service.Agent;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.POJO.ServerState;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ServerRegistry} 的鉴权、状态流转与排序
 */
class ServerRegistryTest {

    private static ServerRegistry registry() {
        Cache<String, ServerState> cache = Caffeine.newBuilder().build();
        return new ServerRegistry(cache, id -> "survival".equals(id) ? "token-1" : null);
    }

    @Test
    void authorizeOnlyAcceptsConfiguredServer() {
        ServerRegistry registry = registry();

        assertTrue(registry.authorize("survival", "token-1"));
        assertFalse(registry.authorize("survival", "token-2"));
        assertFalse(registry.authorize("unknown", "token-1"));
        assertFalse(registry.authorize(null, "token-1"));
        assertFalse(registry.authorize("survival", null));
    }

    @Test
    void metricsUpdateOnlineState() {
        ServerRegistry registry = registry();
        registry.markOnline("survival", Map.of("platform", "paper", "name", "Leaf", "mcVersion", "1.21.11"));
        registry.applyMetrics("survival", Map.of(
                "online", 5, "max", 20, "tps", 19.5, "mspt", 12.3, "avgPing", 42));

        ServerState state = registry.list().getFirst();

        assertTrue(state.online());
        assertEquals("paper", state.platform());
        assertEquals("Leaf", state.name());
        assertEquals("1.21.11", state.mcVersion());
        assertEquals(5, state.onlinePlayers().intValue());
        assertEquals(20, state.maxPlayers().intValue());
        assertEquals(19.5, state.tps(), 1e-9);
        assertEquals(12.3, state.mspt(), 1e-9);
        assertEquals(42L, state.avgPing().longValue());
    }

    @Test
    void helloStartsWithEmptyMetrics() {
        ServerRegistry registry = registry();
        registry.markOnline("survival", Map.of("platform", "paper"));

        ServerState state = registry.list().getFirst();

        assertTrue(state.online());
        assertNull(state.onlinePlayers());
        assertNull(state.maxPlayers());
        assertNull(state.tps());
    }

    @Test
    void offlineClearsMetrics() {
        ServerRegistry registry = registry();
        registry.markOnline("survival", Map.of("platform", "paper"));
        registry.applyMetrics("survival", Map.of(
                "online", 3, "max", 10, "tps", 20.0, "mspt", 5.0, "avgPing", 30));
        long lastReport = registry.list().getFirst().lastSeen();

        registry.markOffline("survival");

        ServerState state = registry.list().getFirst();
        assertFalse(state.online());
        assertEquals(lastReport, state.lastSeen());
        assertEquals("paper", state.platform());
        assertNull(state.onlinePlayers());
        assertNull(state.maxPlayers());
        assertNull(state.tps());
        assertNull(state.mspt());
        assertNull(state.avgPing());
    }

    @Test
    void metricsBeforeHelloAreIgnored() {
        ServerRegistry registry = registry();
        registry.applyMetrics("survival", Map.of("online", 1));

        assertTrue(registry.list().isEmpty());
    }

    @Test
    void listIsSortedByServerId() {
        Cache<String, ServerState> cache = Caffeine.newBuilder().build();
        ServerRegistry registry = new ServerRegistry(cache, id -> "t" + id);
        registry.markOnline("b", Map.of());
        registry.markOnline("a", Map.of());

        List<String> ids = registry.list().stream().map(ServerState::serverId).toList();

        assertEquals(List.of("a", "b"), ids);
    }
}
