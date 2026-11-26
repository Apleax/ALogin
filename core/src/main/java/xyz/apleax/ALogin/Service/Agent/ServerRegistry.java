package xyz.apleax.ALogin.Service.Agent;

import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.POJO.ServerState;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 服务器代理状态：鉴权、在线判定与指标更新
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class ServerRegistry {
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
                null, null, null, null, null));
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
        Long avgPing = metrics.containsKey("avgPing")
                ? Long.valueOf(number(metrics, "avgPing", 0).longValue()) : previous.avgPing();
        stateCache.put(serverId, new ServerState(previous.serverId(), previous.platform(),
                previous.name(), previous.mcVersion(), true, System.currentTimeMillis(),
                onlinePlayers, maxPlayers, tps, mspt, avgPing));
    }

    /**
     * 断开连接：置为离线并清空指标，只保留身份与最后一次上报时间
     */
    public void markOffline(String serverId) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null || !previous.online()) return;
        stateCache.put(serverId, new ServerState(previous.serverId(), previous.platform(),
                previous.name(), previous.mcVersion(), false, previous.lastSeen(),
                null, null, null, null, null));
    }

    /**
     * 全部服务器状态，按 serverId 排序
     */
    public List<ServerState> list() {
        return stateCache.asMap().values().stream()
                .sorted(Comparator.comparing(ServerState::serverId))
                .toList();
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static Number number(Map<String, Object> source, String key, Number fallback) {
        Object value = source.get(key);
        return value instanceof Number number ? number : fallback;
    }
}
