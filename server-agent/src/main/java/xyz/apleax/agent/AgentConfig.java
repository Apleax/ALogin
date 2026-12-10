package xyz.apleax.agent;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * 服务器代理配置
 *
 * @author Apleax
 */
public record AgentConfig(String backend, String serverId, String token, int intervalSeconds, String displayName) {
    /**
     * 持久化 serverId 的文件名，与配置文件同目录
     */
    private static final String SERVER_ID_FILE = "server-id.txt";
    /**
     * serverId 前缀与上限，与后端校验规则一致
     */
    private static final String SERVER_ID_PREFIX = "srv-";
    private static final int SERVER_ID_MAX_LENGTH = 32;
    private static final String TEMPLATE = """
            # ALogin 服务器代理配置
            backend: "wss://www.badqin.top/ws/agent"
            # server-id 可省略：缺省自动生成并写入同目录的 server-id.txt
            # server-id: "srv-0123abcd"
            # 显示名，缺省用平台名
            display-name: ""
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
                    resolveServerId(file, text(raw, "server-id", ""), log),
                    text(raw, "token", ""),
                    Math.max(1, number(raw, "interval-seconds", 5)),
                    text(raw, "display-name", ""));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 把 serverId 写入 server-id.txt（后端重新分配时调用）
     */
    public static void saveServerId(Path configFile, String serverId) {
        try {
            Path serverIdFile = serverIdFile(configFile);
            Files.createDirectories(serverIdFile.getParent());
            Files.writeString(serverIdFile, serverId, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * server-id.txt 的路径：与配置文件同目录
     */
    public static Path serverIdFile(Path configFile) {
        return configFile.toAbsolutePath().getParent().resolve(SERVER_ID_FILE);
    }

    /**
     * serverId 取值：server-id.txt > 显式配置 > 自动生成并写入
     */
    private static String resolveServerId(Path configFile, String explicit, Consumer<String> log) throws IOException {
        String fromFile = readServerId(serverIdFile(configFile), log);
        if (fromFile != null) return fromFile;
        if (isValidServerId(explicit)) return explicit;
        String generated = newServerId();
        saveServerId(configFile, generated);
        log.accept("已生成 serverId " + generated + "，写入 " + serverIdFile(configFile));
        return generated;
    }

    /**
     * 读取 server-id.txt；不存在、为空或格式非法返回 {@code null}
     */
    private static String readServerId(Path serverIdFile, Consumer<String> log) throws IOException {
        if (Files.notExists(serverIdFile)) return null;
        String serverId = Files.readString(serverIdFile, StandardCharsets.UTF_8).trim();
        if (isValidServerId(serverId)) return serverId;
        log.accept("server-id.txt 内容不合法，忽略并重新生成: " + serverIdFile);
        return null;
    }

    private static boolean isValidServerId(String serverId) {
        return serverId != null
                && !serverId.isBlank()
                && serverId.length() <= SERVER_ID_MAX_LENGTH
                && serverId.indexOf('.') < 0;
    }

    private static String newServerId() {
        return SERVER_ID_PREFIX + String.format(Locale.ROOT, "%08x", ThreadLocalRandom.current().nextInt());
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
