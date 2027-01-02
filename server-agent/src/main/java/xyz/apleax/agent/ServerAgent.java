package xyz.apleax.agent;

import java.nio.file.Path;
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
    private final Path configFile;
    private final Map<String, Object> hello;
    private final AgentClient client;

    public ServerAgent(Platform platform, AgentConfig config, Path configFile) {
        this.platform = platform;
        this.config = config;
        this.configFile = configFile;
        this.hello = hello();
        this.client = new AgentClient(config.backend(), hello, platform::log, this::applyAssigned, platform::refreshSkin);
    }

    public void start() {
        if (config.token() == null || config.token().isBlank() || "change-me".equals(config.token())) {
            platform.log("未配置 token，跳过上报");
            return;
        }
        client.start();
        platform.schedule(this::report, config.intervalSeconds() * 1000L);
    }

    /**
     * hello 帧；name 优先用 display-name，缺省用平台名
     */
    private Map<String, Object> hello() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("serverId", config.serverId());
        data.put("token", config.token());
        data.put("platform", platform.id());
        data.put("name", displayName());
        data.put("version", platform.version());
        String mcVersion = platform.mcVersion();
        if (mcVersion != null && !mcVersion.isBlank()) data.put("mcVersion", mcVersion);
        return data;
    }

    private String displayName() {
        String displayName = config.displayName();
        return displayName == null || displayName.isBlank() ? platform.name() : displayName;
    }

    /**
     * 应用后端重新分配的 serverId：更新 hello 帧并写回 server-id.txt
     */
    private void applyAssigned(String serverId) {
        hello.put("serverId", serverId);
        try {
            AgentConfig.saveServerId(configFile, serverId);
        } catch (RuntimeException e) {
            platform.log("写入 server-id.txt 失败: " + e.getMessage());
        }
    }

    private void report() {
        client.sendMetrics(platform.metrics());
    }
}
