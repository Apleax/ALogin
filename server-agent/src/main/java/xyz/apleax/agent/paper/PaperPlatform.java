package xyz.apleax.agent.paper;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import xyz.apleax.agent.Platform;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Paper 侧指标采集
 *
 * @author Apleax
 */
public final class PaperPlatform implements Platform {
    private final JavaPlugin plugin;

    public PaperPlatform(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String id() {
        return "paper";
    }

    @Override
    public String name() {
        return Bukkit.getName();
    }

    @Override
    public String version() {
        return Bukkit.getVersion();
    }

    @Override
    public String mcVersion() {
        return Bukkit.getBukkitVersion();
    }

    @Override
    public Map<String, Object> metrics() {
        double[] tps = Bukkit.getTPS();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("online", Bukkit.getOnlinePlayers().size());
        data.put("max", Bukkit.getMaxPlayers());
        data.put("tps", Math.min(20.0, tps[0]));
        data.put("mspt", Bukkit.getAverageTickTime());
        data.put("avgPing", averagePing());
        data.put("ts", System.currentTimeMillis());
        return data;
    }

    @Override
    public void schedule(Runnable task, long periodMillis) {
        long ticks = Math.max(1, periodMillis / 50);
        Bukkit.getScheduler().runTaskTimer(plugin, task, ticks, ticks);
    }

    @Override
    public void log(String message) {
        plugin.getLogger().info(message);
    }

    private int averagePing() {
        int total = 0;
        int count = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            total += player.getPing();
            count++;
        }
        return count == 0 ? 0 : total / count;
    }
}
