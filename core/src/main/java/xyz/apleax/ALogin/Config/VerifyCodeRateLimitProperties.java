package xyz.apleax.ALogin.Config;

import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;

/**
 * 验证码发信配额配置（对应 {@code ALogin/config.yml} 的 {@code VerifyCodeRateLimit} 节点，B3-3）。
 * <p>
 * 三种 {@code VerifyCode type}（Register / ResetPassword / Login）统一按来源维度限速：
 * <ul>
 *     <li>{@code per-ip-hour}：每个 IP 在 {@code window-minutes} 窗口内的发信上限（默认 10，三种类型合计）；</li>
 *     <li>{@code per-ip-day}：每个 IP 每天（24h 窗口）的发信上限（默认 30；Register/ResetPassword 由配额服务计数，
 *         Login 的日上限沿用 {@link LoginThrottleProperties#dailyLimitPerIp()}，避免同一次发信被两套计数重复扣减）；</li>
 *     <li>{@code per-email-day}：每个邮箱每天（24h 窗口）的发信上限（默认 10；Register/ResetPassword 由配额服务计数，
 *         Login 的每账号日上限沿用 {@link LoginThrottleProperties#dailyLimitPerAccount()}，账号与邮箱一一对应）。</li>
 * </ul>
 * 沿用 {@link LoginThrottleProperties} 的静态 {@code @Inject} 字段风格；数值项非正时回退默认值，
 * 避免手改配置写出 0 窗口/0 上限导致验证码永远 429003。
 *
 * @author Apleax
 */
@Managed
public class VerifyCodeRateLimitProperties {
    private static final int DEFAULT_PER_IP_HOUR = 10;
    private static final int DEFAULT_PER_IP_DAY = 30;
    private static final int DEFAULT_PER_EMAIL_DAY = 10;
    private static final int DEFAULT_WINDOW_MINUTES = 60;

    /**
     * 每 IP 在短窗口内的发信上限（默认 10，三种 VerifyCode 类型合计）
     */
    @Inject("${VerifyCodeRateLimit.per-ip-hour:10}")
    private static int perIpHour;
    /**
     * 每 IP 每天的发信上限（默认 30）
     */
    @Inject("${VerifyCodeRateLimit.per-ip-day:30}")
    private static int perIpDay;
    /**
     * 每邮箱每天的发信上限（默认 10）
     */
    @Inject("${VerifyCodeRateLimit.per-email-day:10}")
    private static int perEmailDay;
    /**
     * 短窗口时长（分钟，默认 60）
     */
    @Inject("${VerifyCodeRateLimit.window-minutes:60}")
    private static int windowMinutes;

    public int perIpHour() {
        return positiveOr(perIpHour, DEFAULT_PER_IP_HOUR);
    }

    public int perIpDay() {
        return positiveOr(perIpDay, DEFAULT_PER_IP_DAY);
    }

    public int perEmailDay() {
        return positiveOr(perEmailDay, DEFAULT_PER_EMAIL_DAY);
    }

    public int windowMinutes() {
        return positiveOr(windowMinutes, DEFAULT_WINDOW_MINUTES);
    }

    private static int positiveOr(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
