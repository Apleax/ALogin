package xyz.apleax.ALogin.Config;

import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;

/**
 * 登录限流配置（对应 {@code ALogin/config.yml} 的 {@code LoginThrottle} 节点）
 * <p>
 * 硬约束：默认值必须是 {@code enabled=false}，本次交付不允许默认开启。
 * 所有数值项非正时回退规格默认值，避免手改配置写错导致窗口为 0 的异常行为。
 *
 * @author Apleax
 */
@Managed
public class LoginThrottleProperties {
    private static final int DEFAULT_WINDOW_MINUTES = 30;
    private static final int DEFAULT_MAX_FAILURES = 3;
    private static final int DEFAULT_LOCK_MINUTES = 10;
    private static final int DEFAULT_VERIFY_GRACE_MINUTES = 10;
    private static final int DEFAULT_CODE_RESEND_SECONDS = 60;
    private static final int DEFAULT_DAILY_LIMIT_PER_ACCOUNT = 10;
    private static final int DEFAULT_DAILY_LIMIT_PER_IP = 30;
    private static final int DEFAULT_IP_FAILURE_THRESHOLD = 10;
    private static final int DEFAULT_IP_WINDOW_MINUTES = 10;
    private static final int DEFAULT_IP_COOLDOWN_MINUTES = 5;

    /**
     * 限流总开关（默认 false；关闭时登录行为与 1.7.0 一致）
     */
    @Inject("${LoginThrottle.enabled:false}")
    private static boolean enabled;
    /**
     * 计数窗口（分钟）
     */
    @Inject("${LoginThrottle.window-minutes:30}")
    private static int windowMinutes;
    /**
     * 窗口内失败多少次触发邮箱验证码挑战
     */
    @Inject("${LoginThrottle.max-failures:3}")
    private static int maxFailures;
    /**
     * 锁定分钟数
     */
    @Inject("${LoginThrottle.lock-minutes:10}")
    private static int lockMinutes;
    /**
     * 验证码通过后又可尝试的分钟数
     */
    @Inject("${LoginThrottle.verify-grace-minutes:10}")
    private static int verifyGraceMinutes;
    /**
     * 验证码重发冷却（秒）
     */
    @Inject("${LoginThrottle.code-resend-seconds:60}")
    private static int codeResendSeconds;
    /**
     * 每日每账号验证码发送上限
     */
    @Inject("${LoginThrottle.daily-limit-per-account:10}")
    private static int dailyLimitPerAccount;
    /**
     * 每日每 IP 验证码发送上限
     */
    @Inject("${LoginThrottle.daily-limit-per-ip:30}")
    private static int dailyLimitPerIp;
    /**
     * 同 IP 密码失败多少次进入冷却
     */
    @Inject("${LoginThrottle.ip-failure-threshold:10}")
    private static int ipFailureThreshold;
    /**
     * IP 失败计数窗口（分钟）
     */
    @Inject("${LoginThrottle.ip-window-minutes:10}")
    private static int ipWindowMinutes;
    /**
     * IP 冷却时长（分钟）
     */
    @Inject("${LoginThrottle.ip-cooldown-minutes:5}")
    private static int ipCooldownMinutes;

    public boolean enabled() {
        return enabled;
    }

    public int windowMinutes() {
        return positiveOr(windowMinutes, DEFAULT_WINDOW_MINUTES);
    }

    public int maxFailures() {
        return positiveOr(maxFailures, DEFAULT_MAX_FAILURES);
    }

    public int lockMinutes() {
        return positiveOr(lockMinutes, DEFAULT_LOCK_MINUTES);
    }

    public int verifyGraceMinutes() {
        return positiveOr(verifyGraceMinutes, DEFAULT_VERIFY_GRACE_MINUTES);
    }

    public int codeResendSeconds() {
        return positiveOr(codeResendSeconds, DEFAULT_CODE_RESEND_SECONDS);
    }

    public int dailyLimitPerAccount() {
        return positiveOr(dailyLimitPerAccount, DEFAULT_DAILY_LIMIT_PER_ACCOUNT);
    }

    public int dailyLimitPerIp() {
        return positiveOr(dailyLimitPerIp, DEFAULT_DAILY_LIMIT_PER_IP);
    }

    public int ipFailureThreshold() {
        return positiveOr(ipFailureThreshold, DEFAULT_IP_FAILURE_THRESHOLD);
    }

    public int ipWindowMinutes() {
        return positiveOr(ipWindowMinutes, DEFAULT_IP_WINDOW_MINUTES);
    }

    public int ipCooldownMinutes() {
        return positiveOr(ipCooldownMinutes, DEFAULT_IP_COOLDOWN_MINUTES);
    }

    private static int positiveOr(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
