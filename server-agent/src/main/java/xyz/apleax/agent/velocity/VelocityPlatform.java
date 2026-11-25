package xyz.apleax.agent.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;
import xyz.apleax.agent.Platform;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Velocity 侧指标采集
 *
 * @author Apleax
 */
public final class VelocityPlatform implements Platform {
    private final ProxyServer proxy;
    private final Object plugin;
    private final Logger logger;

    public VelocityPlatform(ProxyServer proxy, Object plugin, Logger logger) {
        this.proxy = proxy;
        this.plugin = plugin;
        this.logger = logger;
    }

    @Override
    public String id() {
        return "velocity";
    }

    @Override
    public String name() {
        return proxy.getVersion().getName();
    }

    @Override
    public String version() {
        return proxy.getVersion().getVersion();
    }

    @Override
    public String mcVersion() {
        return null;
    }

    @Override
    public Map<String, Object> metrics() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("online", proxy.getPlayerCount());
        data.put("avgPing", averagePing());
        data.put("ts", System.currentTimeMillis());
        return data;
    }

    @Override
    public void schedule(Runnable task, long periodMillis) {
        proxy.getScheduler().buildTask(plugin, task).repeat(periodMillis, TimeUnit.MILLISECONDS).schedule();
    }

    @Override
    public void log(String message) {
        logger.info(message);
    }

    private long averagePing() {
        long total = 0;
        int count = 0;
        for (Player player : proxy.getAllPlayers()) {
            total += player.getPing();
            count++;
        }
        return count == 0 ? 0 : total / count;
    }
}
