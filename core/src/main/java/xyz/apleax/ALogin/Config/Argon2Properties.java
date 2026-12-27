package xyz.apleax.ALogin.Config;

import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;

/**
 * Argon2 并发闸门配置（对应 {@code ALogin/config.yml} 的 {@code Security.argon2} 节点）
 * <p>
 * 每次 Argon2 哈希约占 64MB 内存，必须限制同时哈希的数量，否则并发登录会把堆打爆。
 *
 * @author Apleax
 */
@Managed
public class Argon2Properties {
    /**
     * 默认并发上限
     */
    public static final int DEFAULT_MAX_CONCURRENT = 2;
    /**
     * 并发上限的可配置范围
     */
    public static final int MAX_CONCURRENT_LIMIT = 8;
    /**
     * 默认排队超时（毫秒）
     */
    public static final long DEFAULT_QUEUE_TIMEOUT_MS = 5000L;
    /**
     * 同时进行的 Argon2 哈希上限（范围 1-8，越界回退默认值 2）
     */
    @Inject("${Security.argon2.max-concurrent:2}")
    private static int maxConcurrent;
    /**
     * 获取许可的排队超时（毫秒），超时返回 429004
     */
    @Inject("${Security.argon2.queue-timeout-ms:5000}")
    private static long queueTimeoutMs;

    /**
     * 并发上限：1-8 之外回退默认值 2
     */
    public int maxConcurrent() {
        return maxConcurrent >= 1 && maxConcurrent <= MAX_CONCURRENT_LIMIT
                ? maxConcurrent : DEFAULT_MAX_CONCURRENT;
    }

    /**
     * 排队超时（毫秒），非正值回退默认值 5000
     */
    public long queueTimeoutMs() {
        return queueTimeoutMs > 0 ? queueTimeoutMs : DEFAULT_QUEUE_TIMEOUT_MS;
    }
}
