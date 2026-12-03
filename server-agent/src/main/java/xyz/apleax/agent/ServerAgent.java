package xyz.apleax.agent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 代理入口：配置 + 连接 + 周期上报
 *
 * @author Apleax
 */
public final class ServerAgent {
    private final Platform platform;
    private final AgentConfig config;
    private final AgentClient client;

    public ServerAgent(Platform platform, AgentConfig config) {
        this.platform = platform;
        this.config = config;
        this.client = new AgentClient(config.backend(), hello(), platform::log);
    }

    public void start() {
        if (config.token() == null || config.token().isBlank() || "change-me".equals(config.token())) {
            platform.log("未配置 token，跳过上报");
            return;
        }
        client.start();
        platform.schedule(this::report, config.intervalSeconds() * 1000L);
    }

    private Map<String, Object> hello() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("serverId", config.serverId());
        data.put("token", config.token());
        data.put("platform", platform.id());
        data.put("name", platform.name());
        data.put("version", platform.version());
        String mcVersion = platform.mcVersion();
        if (mcVersion != null && !mcVersion.isBlank()) data.put("mcVersion", mcVersion);
        return data;
    }

    private void report() {
        client.sendMetrics(platform.metrics());
    }
}
