package xyz.apleax.agent.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;
import xyz.apleax.agent.AgentConfig;
import xyz.apleax.agent.ServerAgent;

import java.nio.file.Path;

/**
 * Velocity 插件入口
 *
 * @author Apleax
 */
public final class VelocityAgent {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;

    @Inject
    public VelocityAgent(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialization(ProxyInitializeEvent event) {
        Path configFile = dataDirectory.resolve("config.yml");
        AgentConfig config = AgentConfig.load(configFile, logger::info);
        new ServerAgent(new VelocityPlatform(proxy, this, logger), config, configFile).start();
    }
}
