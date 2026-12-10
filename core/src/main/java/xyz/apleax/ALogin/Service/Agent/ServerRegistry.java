package xyz.apleax.ALogin.Service.Agent;

import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.POJO.ServerState;
import xyz.apleax.ALogin.POJO.ServerView;
import xyz.apleax.ALogin.Util.AgentIds;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 服务器代理状态：鉴权、心跳判定与对外的可用性视图。
 * <p>
 * 存储保留上报原值（{@link ServerState}），心跳判定与门控统一在 {@link #list()} 完成。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class ServerRegistry {
    /**
     * 代理心跳有效期（毫秒）
     */
    static final long PROXY_TIMEOUT_MILLIS = 15_000L;
    /**
     * 子服心跳有效期（毫秒）
     */
    static final long BACKEND_TIMEOUT_MILLIS = 30_000L;
    /**
     * 代理的 platform 取值
     */
    static final String PLATFORM_PROXY = "velocity";
    /**
     * 不可用原因：连接已断开
     */
    public static final String REASON_DISCONNECTED = "disconnected";
    /**
     * 不可用原因：连接还在但心跳过期
     */
    public static final String REASON_HEARTBEAT_TIMEOUT = "heartbeat-timeout";
    /**
     * 不可用原因：代理端不可用，子服一律不计数
     */
    public static final String REASON_PROXY_OFFLINE = "proxy-offline";

    private final Cache<@NotNull String, ServerState> stateCache;
    private final Supplier<String> tokenSupplier;

    public ServerRegistry(@Inject("ServerStateCache") Cache<@NotNull String, ServerState> stateCache) {
        this(stateCache, () -> Solon.cfg().get("agent.token"));
    }

    ServerRegistry(Cache<@NotNull String, ServerState> stateCache, Supplier<String> tokenSupplier) {
        this.stateCache = stateCache;
        this.tokenSupplier = tokenSupplier;
    }

    /**
     * 校验服务器上报凭证：只认全局 {@code agent.token}
     */
    public boolean authorize(String serverId, String token) {
        if (!AgentIds.isValid(serverId) || token == null || token.isBlank()) return false;
        String expected = tokenSupplier.get();
        if (expected == null || expected.isBlank()) {
            log.warn("agent.token 未配置，拒绝服务器代理接入，serverId={}", serverId);
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 握手成功：登记服务器并置为在线，指标从空开始
     */
    public void markOnline(String serverId, Map<String, Object> hello) {
        stateCache.put(serverId, new ServerState(serverId,
                text(hello.get("platform")),
                text(hello.get("name")),
                text(hello.get("mcVersion")),
                true, System.currentTimeMillis(),
                null, null, null, null));
    }

    /**
     * 更新指标；未握手或已离线的服务器直接忽略
     */
    public void applyMetrics(String serverId, Map<String, Object> metrics) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null || !previous.online()) return;
        // 可空指标必须显式装箱：三元表达式里 double 与 Double 混用会自动拆箱，缺值时 NPE
        Integer onlinePlayers = metrics.containsKey("online")
                ? Integer.valueOf(number(metrics, "online", 0).intValue()) : previous.onlinePlayers();
        Integer maxPlayers = metrics.containsKey("max")
                ? Integer.valueOf(number(metrics, "max", 0).intValue()) : previous.maxPlayers();
        Double tps = metrics.containsKey("tps")
                ? Double.valueOf(number(metrics, "tps", 0).doubleValue()) : previous.tps();
        Double mspt = metrics.containsKey("mspt")
                ? Double.valueOf(number(metrics, "mspt", 0).doubleValue()) : previous.mspt();
        stateCache.put(serverId, new ServerState(previous.serverId(), previous.platform(),
                previous.name(), previous.mcVersion(), true, System.currentTimeMillis(),
                onlinePlayers, maxPlayers, tps, mspt));
    }

    /**
     * 断开连接：置为离线并清空指标，只保留身份与最后一次上报时间
     */
    public void markOffline(String serverId) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null || !previous.online()) return;
        stateCache.put(serverId, new ServerState(previous.serverId(), previous.platform(),
                previous.name(), previous.mcVersion(), false, previous.lastSeen(),
                null, null, null, null));
    }

    /**
     * 对外视图：按 serverId 排序，逐个套用心跳与门控规则。
     * <p>
     * 规则见 {@link ServerView}；不可用的服务器仍保留在列表里（便于前端展示"维护中"），
     * 但人数与 TPS/MSPT 一律为 {@code null}，不拿旧值充数。
     */
    public List<ServerView> list() {
        long now = System.currentTimeMillis();
        List<ServerState> all = stateCache.asMap().values().stream()
                .sorted(Comparator.comparing(ServerState::serverId))
                .toList();
        boolean proxyAvailable = all.stream().anyMatch(state -> isProxy(state)
                && unavailableReason(state, now, true) == null);
        return all.stream().map(state -> view(state, now, proxyAvailable)).toList();
    }

    private ServerView view(ServerState state, long now, boolean proxyAvailable) {
        String reason = unavailableReason(state, now, proxyAvailable);
        boolean available = reason == null;
        return new ServerView(state.serverId(), state.platform(), state.name(), state.mcVersion(),
                available, reason, state.lastSeen(),
                available ? state.onlinePlayers() : null,
                available ? state.maxPlayers() : null,
                available ? state.tps() : null,
                available ? state.mspt() : null);
    }

    /**
     * 判定某台服务器是否可用；可用返回 {@code null}，否则返回原因
     *
     * @param proxyAvailable 评估对象是代理自身时传 {@code true}（自己不受门控约束）
     */
    private static String unavailableReason(ServerState state, long now, boolean proxyAvailable) {
        if (!state.online()) return REASON_DISCONNECTED;
        long timeout = isProxy(state) ? PROXY_TIMEOUT_MILLIS : BACKEND_TIMEOUT_MILLIS;
        if (now - state.lastSeen() > timeout) return REASON_HEARTBEAT_TIMEOUT;
        if (!isProxy(state) && !proxyAvailable) return REASON_PROXY_OFFLINE;
        return null;
    }

    private static boolean isProxy(ServerState state) {
        return PLATFORM_PROXY.equalsIgnoreCase(state.platform());
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static Number number(Map<String, Object> source, String key, Number fallback) {
        Object value = source.get(key);
        return value instanceof Number number ? number : fallback;
    }
}
