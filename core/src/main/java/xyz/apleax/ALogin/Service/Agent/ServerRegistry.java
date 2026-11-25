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

/**
 * 服务器代理状态：鉴权、在线判定与指标更新
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class ServerRegistry {
    private final Cache<@NotNull String, ServerState> stateCache;
    private final Map<String, String> tokens;

    public ServerRegistry(@Inject("ServerStateCache") Cache<@NotNull String, ServerState> stateCache) {
        this(stateCache, loadTokens());
    }

    ServerRegistry(Cache<@NotNull String, ServerState> stateCache, Map<String, String> tokens) {
        this.stateCache = stateCache;
        this.tokens = tokens;
    }

    /**
     * 校验服务器上报凭证
     */
    public boolean authorize(String serverId, String token) {
        if (serverId == null || token == null) return false;
        String expected = tokens.get(serverId);
        if (expected == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 握手成功：登记服务器并置为在线
     */
    public void markOnline(String serverId, Map<String, Object> hello) {
        ServerState previous = stateCache.getIfPresent(serverId);
        ServerState state = new ServerState(serverId,
                text(hello.get("platform")),
                text(hello.get("name")),
                text(hello.get("mcVersion")),
                true, System.currentTimeMillis(),
                previous == null ? 0 : previous.onlinePlayers(),
                previous == null ? null : previous.maxPlayers(),
                previous == null ? null : previous.tps(),
                previous == null ? null : previous.mspt(),
                previous == null ? null : previous.avgPing());
        stateCache.put(serverId, state);
    }

    /**
     * 更新指标；未握手的服务器直接忽略
     */
    public void applyMetrics(String serverId, Map<String, Object> metrics) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null) return;
        int onlinePlayers = number(metrics, "online", previous.onlinePlayers()).intValue();
        // 三个可空指标必须显式装箱：三元表达式里 double 与 Double 混用会自动拆箱，缺值时 NPE
        Integer maxPlayers = metrics.containsKey("max")
                ? Integer.valueOf(number(metrics, "max", 0).intValue()) : previous.maxPlayers();
        Double tps = metrics.containsKey("tps")
                ? Double.valueOf(number(metrics, "tps", 0).doubleValue()) : previous.tps();
        Double mspt = metrics.containsKey("mspt")
                ? Double.valueOf(number(metrics, "mspt", 0).doubleValue()) : previous.mspt();
        Long avgPing = metrics.containsKey("avgPing")
                ? Long.valueOf(number(metrics, "avgPing", 0).longValue()) : previous.avgPing();
        stateCache.put(serverId, previous.with(true, System.currentTimeMillis(),
                onlinePlayers, maxPlayers, tps, mspt, avgPing));
    }

    /**
     * 断开连接：置为离线，保留最后一次上报内容
     */
    public void markOffline(String serverId) {
        ServerState previous = stateCache.getIfPresent(serverId);
        if (previous == null || !previous.online()) return;
        stateCache.put(serverId, previous.with(false, System.currentTimeMillis(),
                previous.onlinePlayers(), previous.maxPlayers(),
                previous.tps(), previous.mspt(), previous.avgPing()));
    }

    /**
     * 全部服务器状态，按 serverId 排序
     */
    public List<ServerState> list() {
        return stateCache.asMap().values().stream()
                .sorted(Comparator.comparing(ServerState::serverId))
                .toList();
    }

    private static Map<String, String> loadTokens() {
        Map<String, String> tokens = Solon.cfg().getMap("agent.servers");
        return tokens == null ? Map.of() : Map.copyOf(tokens);
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static Number number(Map<String, Object> source, String key, Number fallback) {
        Object value = source.get(key);
        return value instanceof Number number ? number : fallback;
    }
}
