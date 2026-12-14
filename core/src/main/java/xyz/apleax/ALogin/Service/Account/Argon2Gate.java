package xyz.apleax.ALogin.Service.Account;

import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Config.Argon2Properties;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Argon2 全局并发闸门（规格 §3.6/T5）
 * <p>
 * 每次 Argon2 哈希约占 64MB 内存，必须限制同时哈希的数量；获取不到许可（排队超时）返回 429004，
 * 让登录在过载时优雅退让而不是把堆打爆。
 * <p>
 * 用法：包住<b>所有</b> Argon2 调用点（网页登录、游戏登录、注册、重置密码、pepper 升级重哈希）。
 * 单次只持有一个许可；升级的第二次哈希重新调用 {@link #call(Supplier)} 获取，不在已持有的许可内嵌套。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class Argon2Gate {
    private final Semaphore permits;
    private final long queueTimeoutMs;

    /**
     * 生产构造：参数来自 {@code Security.argon2.*}
     */
    public Argon2Gate(Argon2Properties properties) {
        this(properties.maxConcurrent(), properties.queueTimeoutMs());
    }

    /**
     * 测试构造（包内可见，不参与 Solon 装配）
     */
    Argon2Gate(int maxConcurrent, long queueTimeoutMs) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent 必须 >= 1：" + maxConcurrent);
        // 公平模式：避免排队线程饥饿
        this.permits = new Semaphore(maxConcurrent, true);
        this.queueTimeoutMs = queueTimeoutMs > 0 ? queueTimeoutMs : Argon2Properties.DEFAULT_QUEUE_TIMEOUT_MS;
        log.info("Argon2Gate 已启用：maxConcurrent={}，queueTimeout={}ms", maxConcurrent, this.queueTimeoutMs);
    }

    /**
     * 在许可内执行哈希；排队超时抛 429004，等待被中断时恢复中断标志并抛 503005
     */
    public <T> T call(Supplier<T> task) {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(queueTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.of(ErrorCode.REQUEST_INTERRUPTED);
        }
        if (!acquired) {
            long retryAfterSeconds = Math.max(1L, (queueTimeoutMs + 999L) / 1000L);
            throw ApiException.withData(ErrorCode.LOGIN_BUSY, Map.of("retryAfterSeconds", retryAfterSeconds));
        }
        try {
            return task.get();
        } finally {
            permits.release();
        }
    }
}
