package xyz.apleax.ALogin.Util;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * 服务器代理标识：规则校验与随机生成
 *
 * @author Apleax
 */
public final class AgentIds {
    /**
     * serverId 前缀
     */
    public static final String PREFIX = "srv-";
    /**
     * serverId 最大长度
     */
    public static final int MAX_LENGTH = 32;

    private AgentIds() {
    }

    /**
     * 校验 serverId：非空、不超过 32 位、不含点
     */
    public static boolean isValid(String serverId) {
        return serverId != null
                && !serverId.isBlank()
                && serverId.length() <= MAX_LENGTH
                && serverId.indexOf('.') < 0;
    }

    /**
     * 生成一个未被占用的 serverId：{@code srv-} 前缀 + 8 位小写 hex
     */
    public static String newServerId(Predicate<String> taken) {
        while (true) {
            String serverId = PREFIX + String.format(Locale.ROOT, "%08x", ThreadLocalRandom.current().nextInt());
            if (!taken.test(serverId)) return serverId;
        }
    }
}
