package xyz.apleax.ALogin.Geyser;

import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * role.txt 引导(类似 eula.txt): 首启生成模板, 部署方填 login/game 后重启 Geyser。
 * 角色只在启动时解析一次, 解析不出来就不注册任何流程, 避免用错角色跑错链路。
 *
 * @author Apleax
 */
final class RoleBootstrap {
    static final String FILE_NAME = "role.txt";
    private static final String KEY = "role";
    private static final String TEMPLATE = """
            # ALogin Geyser 扩展引导文件（类似 eula.txt）
            # login = 登录服侧：表单登录、签发票据、把玩家转到游戏服
            # game  = 游戏服侧：消费票据、注入 token、交给 Velocity
            # 设置后重启 Geyser
            role=
            """;

    private RoleBootstrap() {
    }

    /**
     * 读取(必要时生成) role.txt
     *
     * @return 解析出的角色; 首启刚生成模板、内容为空、值非法或读写失败时返回 null(不注册流程)
     */
    static Role load(Path dataFolder, ExtensionLogger logger) {
        Path path = dataFolder.resolve(FILE_NAME);
        try {
            if (Files.notExists(path)) {
                Files.createDirectories(dataFolder);
                Files.writeString(path, TEMPLATE, StandardCharsets.UTF_8);
                logger.info("Generated role.txt; set role=login|game and restart Geyser.");
                return null;
            }
            String value = readRole(path);
            if (value == null || value.isBlank()) {
                logger.error("role.txt has no role set; set role=login|game and restart Geyser.");
                return null;
            }
            Role role = Role.from(value);
            if (role == null) {
                logger.error("Invalid role '" + value + "' in role.txt; expected login or game.");
                return null;
            }
            return role;
        } catch (Exception e) {
            logger.error("Failed to read or generate role.txt", e);
            return null;
        }
    }

    /**
     * 逐行找 role=...: 忽略空行与 # 注释, 允许等号两侧有空白
     */
    private static String readRole(Path path) throws IOException {
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int separator = trimmed.indexOf('=');
            if (separator < 0) continue;
            if (!KEY.equals(trimmed.substring(0, separator).strip())) continue;
            return trimmed.substring(separator + 1).strip();
        }
        return null;
    }
}
