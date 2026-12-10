package xyz.apleax.agent.paper;

import org.bukkit.plugin.java.JavaPlugin;
import xyz.apleax.agent.AgentConfig;
import xyz.apleax.agent.ServerAgent;

import java.nio.file.Path;

/**
 * Paper 插件入口
 *
 * @author Apleax
 */
public final class PaperAgent extends JavaPlugin {
    @Override
    public void onEnable() {
        Path configFile = getDataFolder().toPath().resolve("config.yml");
        AgentConfig config = AgentConfig.load(configFile, getLogger()::info);
        new ServerAgent(new PaperPlatform(this), config, configFile).start();
    }
}
