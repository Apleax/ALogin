package xyz.apleax.agent.paper;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import xyz.apleax.agent.Platform;
import xyz.apleax.agent.SkinRefresh;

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
        data.put("ts", System.currentTimeMillis());
        return data;
    }

    @Override
    public void schedule(Runnable task, long periodMillis) {
        long ticks = Math.max(1, periodMillis / 50);
        Bukkit.getScheduler().runTaskTimer(plugin, task, ticks, ticks);
    }

    @Override
    public void refreshSkin(SkinRefresh refresh) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player player = Bukkit.getPlayer(refresh.playerUuid());
                PaperSkinRefresher.refresh(player, refresh, this::logRefreshError);
            });
        } catch (RuntimeException e) {
            logRefreshError(e);
            // 排程失败（如插件正在禁用）时只能尽力提示在线玩家，查找或发送失败都不影响连接线程
            try {
                PaperSkinRefresher.notifyFailure(Bukkit.getPlayer(refresh.playerUuid()));
            } catch (RuntimeException ignored) {
                // 玩家提示失败静默处理
            }
        }
    }

    private void logRefreshError(RuntimeException e) {
        // 只记录异常类型，不记录消息/堆栈，避免带出纹理值或签名
        plugin.getLogger().warning("皮肤刷新异常: " + e.getClass().getName());
    }

    @Override
    public void log(String message) {
        plugin.getLogger().info(message);
    }


}
