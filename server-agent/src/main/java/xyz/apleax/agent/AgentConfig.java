package xyz.apleax.agent;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 服务器代理配置
 *
 * @author Apleax
 */
public record AgentConfig(String backend, String serverId, String token, int intervalSeconds) {
    private static final String TEMPLATE = """
            # ALogin 服务器代理配置
            backend: "wss://www.badqin.top/ws/agent"
            server-id: "survival"
            token: "change-me"
            interval-seconds: 5
            """;

    /**
     * 读取配置，文件不存在时生成默认配置
     */
    public static AgentConfig load(Path file, Consumer<String> log) {
        try {
            if (Files.notExists(file)) {
                Files.createDirectories(file.toAbsolutePath().getParent());
                Files.writeString(file, TEMPLATE, StandardCharsets.UTF_8);
                log.accept("已生成默认配置，请填写后端地址与 token 后重启: " + file);
            }
            Map<?, ?> raw = new Yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            return new AgentConfig(
                    text(raw, "backend", "wss://www.badqin.top/ws/agent"),
                    text(raw, "server-id", "unknown"),
                    text(raw, "token", ""),
                    Math.max(1, number(raw, "interval-seconds", 5)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String text(Map<?, ?> raw, String key, String fallback) {
        Object value = raw == null ? null : raw.get(key);
        return value == null ? fallback : value.toString().trim();
    }

    private static int number(Map<?, ?> raw, String key, int fallback) {
        Object value = raw == null ? null : raw.get(key);
        return value instanceof Number number ? number.intValue() : fallback;
    }
}
