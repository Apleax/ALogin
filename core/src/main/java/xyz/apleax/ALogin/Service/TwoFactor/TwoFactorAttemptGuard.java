package xyz.apleax.ALogin.Service.TwoFactor;

import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TOTP 失败计数与短时冷却。只保存在当前进程；重启清零，不改变密码失败计数。
 * 默认 10 分钟内累计 10 次失败后冷却 10 分钟，成功验证清零。
 *
 * @author Apleax
 */
@Managed
public class TwoFactorAttemptGuard {
    static final int MAX_FAILURES = 10;
    static final Duration WINDOW = Duration.ofMinutes(10);
    static final Duration COOLDOWN = Duration.ofMinutes(10);
    private final Clock clock;
    private final Map<String, FailureWindow> windows = new ConcurrentHashMap<>();

    public TwoFactorAttemptGuard() {
        this(Clock.systemUTC());
    }

    private TwoFactorAttemptGuard(Clock clock) {
        this.clock = clock;
    }

    public static TwoFactorAttemptGuard forTest(Clock clock) {
        return new TwoFactorAttemptGuard(clock);
    }

    /**
     * 冷却中抛出 429005，data.retryAfterSeconds 供各客户端展示重试时间。
     */
    public void assertAllowed(String account) {
        FailureWindow window = windows.get(account);
        if (window == null) return;
        long now = clock.millis();
        long retryMillis;
        synchronized (window) {
            if (window.lockedUntilMillis <= now) return;
            retryMillis = window.lockedUntilMillis - now;
        }
        long seconds = Math.max(1L, Math.ceilDiv(retryMillis, 1000L));
        long minutes = Math.max(1L, Math.ceilDiv(seconds, 60L));
        throw ApiException.withData(ErrorCode.TWO_FACTOR_THROTTLED,
                Map.of("retryAfterSeconds", seconds), minutes);
    }

    public void recordFailure(String account) {
        long now = clock.millis();
        FailureWindow window = windows.computeIfAbsent(account, ignored -> new FailureWindow());
        synchronized (window) {
            while (!window.failures.isEmpty() && now - window.failures.peekFirst() >= WINDOW.toMillis()) {
                window.failures.removeFirst();
            }
            window.failures.addLast(now);
            if (window.failures.size() >= MAX_FAILURES) {
                window.lockedUntilMillis = now + COOLDOWN.toMillis();
                window.failures.clear();
            }
        }
    }

    public void recordSuccess(String account) {
        windows.remove(account);
    }

    /**
     * 测试清理，生产不调用。
     */
    public void clearAll() {
        windows.clear();
    }

    private static final class FailureWindow {
        private final ArrayDeque<Long> failures = new ArrayDeque<>();
        private long lockedUntilMillis;
    }
}
