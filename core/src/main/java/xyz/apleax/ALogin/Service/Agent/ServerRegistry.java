package xyz.apleax.ALogin.Service.Agent;

import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.POJO.ServerState;
import xyz.apleax.ALogin.POJO.ServerView;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 服务器代理状态：鉴权、心跳判定与对外的可用性推导。
 * <p>
 * 存储的是"最后一次收到上报时的原始记录"（{@link ServerState}），不做任何过滤；
 * 对外一律走 {@link #list()}，在那里统一做心跳判定与代理门控，保证规则只有一处实现。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class ServerRegistry {
    /**
     * 代理心跳有效期：3 个上报周期（默认 5 秒一次）
     */
    static final long PROXY_TIMEOUT_MILLIS = 15_000L;
    /**
     * 子服心跳有效期：放宽到 30 秒，容忍 GC 抖动导致的偶发丢包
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
    private final Function<String, String> tokenLookup;

    public ServerRegistry(@Inject("ServerStateCache") Cache<@NotNull String, ServerState> stateCache) {
        this(stateCache, serverId -> Solon.cfg().get("agent.servers." + serverId));
    }

    ServerRegistry(Cache<@NotNull String, ServerState> stateCache, Function<String, String> tokenLookup) {
        this.stateCache = stateCache;
        this.tokenLookup = tokenLookup;
    }

    /**
     * 校验服务器上报凭证
     */
    public boolean authorize(String serverId, String token) {
        // serverId 直接拼进配置路径，带点的 id 会越界读到别的配置项
        if (serverId == null || token == null || serverId.isBlank() || serverId.contains(".")) return false;
        String expected = tokenLookup.apply(serverId);
        if (expected == null) return false;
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
     * 更新指标；未握手的服务器直接忽略
     */
    public void applyMetrics(String serverId, Map<String, Object> metrics) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null) return;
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
