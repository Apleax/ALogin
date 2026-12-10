package xyz.apleax.ALogin.Service.Agent;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.POJO.ServerState;
import xyz.apleax.ALogin.POJO.ServerView;
import xyz.apleax.ALogin.Util.AgentIds;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ServerRegistry} 的鉴权、心跳判定与代理门控。
 */
class ServerRegistryTest {
    private static final long NOW = System.currentTimeMillis();

    private static Cache<String, ServerState> newCache() {
        return Caffeine.newBuilder().build();
    }

    private static ServerRegistry registry(Cache<String, ServerState> cache) {
        return new ServerRegistry(cache, () -> "token-1");
    }

    private static ServerState state(String id, String platform, boolean online, long lastSeen,
                                     Integer onlinePlayers, Integer maxPlayers, Double tps, Double mspt) {
        return new ServerState(id, platform, "name-" + id, "1.21.11", online, lastSeen,
                onlinePlayers, maxPlayers, tps, mspt);
    }

    private static ServerState healthyProxy() {
        return state("proxy", "velocity", true, NOW, 12, null, null, null);
    }

    private static ServerState healthyBackend(String id) {
        return state(id, "paper", true, NOW, 5, 20, 19.5, 12.3);
    }

    private static ServerView view(List<ServerView> views, String serverId) {
        return views.stream().filter(v -> v.serverId().equals(serverId)).findFirst().orElseThrow();
    }

    @Test
    void authorizeAcceptsGlobalToken() {
        ServerRegistry registry = registry(newCache());

        assertTrue(registry.authorize("survival", "token-1"));
        assertTrue(registry.authorize("srv-0123abcd", "token-1"), "任意合法 serverId 用同一全局 token 都能通过");
    }

    @Test
    void authorizeRejectsWrongToken() {
        ServerRegistry registry = registry(newCache());

        assertFalse(registry.authorize("survival", "token-2"));
        assertFalse(registry.authorize("survival", ""));
        assertFalse(registry.authorize("survival", null));
    }

    @Test
    void authorizeRejectsWhenTokenNotConfigured() {
        assertFalse(new ServerRegistry(newCache(), () -> null).authorize("survival", "token-1"));
        assertFalse(new ServerRegistry(newCache(), () -> "  ").authorize("survival", "token-1"));
    }

    @Test
    void authorizeRejectsInvalidServerId() {
        ServerRegistry registry = registry(newCache());

        assertFalse(registry.authorize(null, "token-1"));
        assertFalse(registry.authorize("   ", "token-1"));
        assertFalse(registry.authorize("a.b", "token-1"), "带点的 serverId 不合法");
        assertFalse(registry.authorize("x".repeat(AgentIds.MAX_LENGTH + 1), "token-1"), "超过 32 位不合法");
        assertTrue(registry.authorize("x".repeat(AgentIds.MAX_LENGTH), "token-1"), "32 位边界合法");
    }

    @Test
    void backendIsAvailableWhenProxyIsAlive() {
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", healthyProxy());
        cache.put("survival", healthyBackend("survival"));

        List<ServerView> views = registry(cache).list();

        ServerView backend = view(views, "survival");
        assertTrue(backend.available());
        assertNull(backend.unavailableReason());
        assertEquals(5, backend.onlinePlayers().intValue());
        assertEquals(19.5, backend.tps(), 1e-9);
    }

    @Test
    void backendIsHiddenByGateWhenNoProxyReported() {
        Cache<String, ServerState> cache = newCache();
        cache.put("survival", healthyBackend("survival"));

        ServerView backend = view(registry(cache).list(), "survival");

        assertFalse(backend.available());
        assertEquals(ServerRegistry.REASON_PROXY_OFFLINE, backend.unavailableReason());
        assertNull(backend.onlinePlayers(), "不可用时不能拿旧值充数");
        assertNull(backend.tps());
        assertNull(backend.mspt());
        assertEquals(NOW, backend.lastSeen(), "最后上报时间仍然保留");
    }

    @Test
    void staleProxyMakesEverythingUnavailable() {
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", state("proxy", "velocity", true, NOW - ServerRegistry.PROXY_TIMEOUT_MILLIS - 1_000,
                12, null, null, null));
        cache.put("survival", healthyBackend("survival"));

        List<ServerView> views = registry(cache).list();

        assertEquals(ServerRegistry.REASON_HEARTBEAT_TIMEOUT, view(views, "proxy").unavailableReason());
        assertEquals(ServerRegistry.REASON_PROXY_OFFLINE, view(views, "survival").unavailableReason());
        assertNull(view(views, "proxy").onlinePlayers());
    }

    @Test
    void staleBackendDoesNotAffectFreshBackends() {
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", healthyProxy());
        cache.put("lobby", healthyBackend("lobby"));
        cache.put("shop", state("shop", "paper", true, NOW - ServerRegistry.BACKEND_TIMEOUT_MILLIS - 1_000,
                3, 10, 20.0, 5.0));

        List<ServerView> views = registry(cache).list();

        assertTrue(view(views, "lobby").available());
        assertFalse(view(views, "shop").available());
        assertEquals(ServerRegistry.REASON_HEARTBEAT_TIMEOUT, view(views, "shop").unavailableReason());
        assertNull(view(views, "shop").tps());
    }

    @Test
    void backendSurvivesProxyTimeoutLongerThanProxyItself() {
        // 20 秒前的心跳：已超过代理的 15 秒，但没超过子服的 30 秒
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", state("proxy", "velocity", true, NOW - 20_000, 12, null, null, null));
        cache.put("survival", state("survival", "paper", true, NOW - 20_000, 5, 20, 19.5, 12.3));

        List<ServerView> views = registry(cache).list();

        assertEquals(ServerRegistry.REASON_HEARTBEAT_TIMEOUT, view(views, "proxy").unavailableReason());
        // 子服本身没超时，但代理挂了 → 仍然被门控
        assertEquals(ServerRegistry.REASON_PROXY_OFFLINE, view(views, "survival").unavailableReason());
    }

    @Test
    void disconnectedServerIsUnavailable() {
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", healthyProxy());
        cache.put("survival", state("survival", "paper", false, NOW, null, null, null, null));

        ServerView backend = view(registry(cache).list(), "survival");

        assertFalse(backend.available());
        assertEquals(ServerRegistry.REASON_DISCONNECTED, backend.unavailableReason());
    }

    @Test
    void metricsUpdateLiveState() {
        ServerRegistry registry = registry(newCache());
        registry.markOnline("proxy", java.util.Map.of("platform", "velocity"));
        registry.markOnline("survival", java.util.Map.of("platform", "paper", "name", "Leaf", "mcVersion", "1.21.11"));
        registry.applyMetrics("survival", java.util.Map.of(
                "online", 5, "max", 20, "tps", 19.5, "mspt", 12.3));

        ServerView view = registry.list().stream()
                .filter(v -> v.serverId().equals("survival")).findFirst().orElseThrow();

        assertTrue(view.available());
        assertEquals("Leaf", view.name());
        assertEquals(5, view.onlinePlayers().intValue());
        assertEquals(20, view.maxPlayers().intValue());
        assertEquals(19.5, view.tps(), 1e-9);
        assertEquals(12.3, view.mspt(), 1e-9);
    }

    @Test
    void offlineClearsMetricsButKeepsIdentity() {
        ServerRegistry registry = registry(newCache());
        registry.markOnline("proxy", java.util.Map.of("platform", "velocity"));
        registry.markOnline("survival", java.util.Map.of("platform", "paper", "name", "Leaf"));
        registry.applyMetrics("survival", java.util.Map.of("online", 3, "max", 10, "tps", 20.0, "mspt", 5.0));

        registry.markOffline("survival");

        ServerView view = registry.list().stream().filter(v -> v.serverId().equals("survival")).findFirst().orElseThrow();
        assertFalse(view.available());
        assertEquals(ServerRegistry.REASON_DISCONNECTED, view.unavailableReason());
        assertEquals("Leaf", view.name());
        assertNull(view.onlinePlayers());
        assertNull(view.tps());
    }

    @Test
    void metricsBeforeHelloAreIgnored() {
        ServerRegistry registry = registry(newCache());
        registry.applyMetrics("survival", java.util.Map.of("online", 1));

        assertTrue(registry.list().isEmpty());
    }

    @Test
    void listIsSortedByServerId() {
        Cache<String, ServerState> cache = newCache();
        cache.put("proxy", healthyProxy());
        cache.put("b", healthyBackend("b"));
        cache.put("a", healthyBackend("a"));

        List<String> ids = registry(cache).list().stream().map(ServerView::serverId).toList();

        assertEquals(List.of("a", "b", "proxy"), ids);
    }
}
