package xyz.apleax.agent.paper;

import org.bukkit.plugin.java.JavaPlugin;
import xyz.apleax.agent.AgentConfig;
import xyz.apleax.agent.ServerAgent;

/**
 * Paper 插件入口
 *
 * @author Apleax
 */
public final class PaperAgent extends JavaPlugin {
    @Override
    public void onEnable() {
        AgentConfig config = AgentConfig.load(getDataFolder().toPath().resolve("config.yml"), getLogger()::info);
        new ServerAgent(new PaperPlatform(this), config).start();
    }
}
