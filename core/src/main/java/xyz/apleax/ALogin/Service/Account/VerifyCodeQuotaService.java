package xyz.apleax.ALogin.Service.Account;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 验证码发信配额（B3-3 / R-09 剩余）：按来源（IP）与收件邮箱统一限制三种 {@link VerifyCodeType} 的发信。
 * <p>
 * 三个维度（阈值来自 {@code VerifyCodeRateLimit.*}，见 {@link VerifyCodeRateLimitProperties}），
 * <b>Register / ResetPassword / Login 三种类型统一检查、统一计数</b>：
 * <ul>
 *     <li><b>IP 短窗口</b>（默认 10 次 / {@code window-minutes}=60 分钟）：三种类型共用同一个计数器；</li>
 *     <li><b>IP 日窗口</b>（默认 30 次 / 24h）：三种类型共用同一个计数器；</li>
 *     <li><b>邮箱日窗口</b>（默认 10 次 / 24h）：三种类型共用同一个邮箱键（小写归一，避免大小写绕过）；
 *         Login 使用账号存储邮箱（与验证码 key / 收件人同源）。</li>
 * </ul>
 * 因此跨类型的来源/邮箱日总发信量严格受限（每 IP ≤ {@code per-ip-day}、每邮箱 ≤ {@code per-email-day}）。
 * <p>
 * {@link LoginThrottleService} 既有的 30/IP（{@code IpSendQuotaCache}）与 10/账号（{@code login_throttle.send_count}）
 * 保留为<b>二次防御</b>（登录纵向自己的上限，不删除、不改 DB 语义）；由于共享计数已覆盖全部三种类型，
 * 跨类型统一口径由本服务承担。
 * <p>
 * <b>并发与窗口</b>：所有计数读写都在 {@link #lock} 内完成（检查 + 扣减是一个原子步骤）；
 * 计数只放内存（Caffeine，TTL 与上限防止被大量随机 IP/邮箱撑爆内存），重启失效可接受（与 IpSendQuotaCache 一致）。
 * 窗口为固定窗口：从窗口内第一次发信时刻起算，过期后重新计数。
 * <p>
 * <b>只统计真正发出去的信</b>：{@link #reserve} 先预留，60s 冷却（429001）、发送失败（503001）
 * 或其它异常未真正发信时由调用方 {@link #refund} 退还；Login 侧与既有 IP 日配额、账号日配额的回退语义一致。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class VerifyCodeQuotaService {
    private static final long SECOND_MILLIS = 1000L;
    private static final long MINUTE_MILLIS = 60_000L;
    private static final long DAY_MILLIS = 24 * 60 * 60 * 1000L;
    /**
     * 单类计数缓存条目上限（避免大量伪造来源/邮箱撑爆内存；正常发信量远小于此）
     */
    private static final int CACHE_MAX_SIZE = 10_000;

    private final Settings settings;
    private final Cache<String, Window> ipHourWindows;
    private final Cache<String, Window> ipDayWindows;
    private final Cache<String, Window> emailDayWindows;
    /**
     * 计数读写锁：reserve/tryReserve/refund 都是"多键检查 + 扣减"，必须整体互斥
     */
    private final Object lock = new Object();

    public VerifyCodeQuotaService(VerifyCodeRateLimitProperties properties) {
        this.settings = from(properties);
        this.ipHourWindows = newWindowCache(settings.hourWindowMillis());
        this.ipDayWindows = newWindowCache(DAY_MILLIS);
        this.emailDayWindows = newWindowCache(DAY_MILLIS);
    }

    /**
     * 把配置映射成配额参数（单独抽出来，便于单测直接验证默认值）
     */
    static Settings from(VerifyCodeRateLimitProperties properties) {
        VerifyCodeRateLimitProperties source = properties == null ? new VerifyCodeRateLimitProperties() : properties;
        return new Settings(source.perIpHour(), source.perIpDay(), source.perEmailDay(),
                source.windowMinutes() * MINUTE_MILLIS);
    }

    private static Cache<String, Window> newWindowCache(long ttlMillis) {
        return Caffeine.newBuilder()
                .maximumSize(CACHE_MAX_SIZE)
                .expireAfterWrite(Duration.ofMillis(Math.max(1L, ttlMillis)))
                .build();
    }

    /**
     * 为一次验证码发送预留配额（IP 短窗口 + IP 日窗口 + 邮箱日窗口）。三种 {@link VerifyCodeType} 共用这些计数器，
     * 因此 Register / ResetPassword / Login 的发信在来源与邮箱维度上是统一口径。
     *
     * @param type 验证码类型（仅用于日志与维度定位）
     * @param email 收件邮箱（按小写归一作为邮箱维度键）
     * @param ip 已解析的客户端 IP（{@link xyz.apleax.ALogin.Util.ClientIp#resolve} 的结果；可为 null，此时跳过 IP 维度）
     * @param now 当前时间（epoch 毫秒；由调用方传入，单测可用假时钟）
     * @return 预留凭据；任一维度超限时抛出 429003（data.retryAfterSeconds 为剩余秒）
     * @throws ApiException 429003（配额超限）
     */
    public SendTicket reserve(VerifyCodeType type, String email, String ip, long now) {
        String ipKey = normalizeIp(ip);
        String emailKey = normalizeEmail(email);
        synchronized (lock) {
            if (ipKey != null) {
                Window hour = active(ipHourWindows, ipKey, now, settings.hourWindowMillis());
                if (hour != null && hour.count() >= settings.perIpHour()) {
                    throw throttled(type, ipKey, emailKey, "IP_HOUR",
                            settings.hourWindowMillis() - (now - hour.start()));
                }
                Window ipDay = active(ipDayWindows, ipKey, now, DAY_MILLIS);
                if (ipDay != null && ipDay.count() >= settings.perIpDay()) {
                    throw throttled(type, ipKey, emailKey, "IP_DAY", DAY_MILLIS - (now - ipDay.start()));
                }
            }
            if (emailKey != null) {
                Window emailDay = active(emailDayWindows, emailKey, now, DAY_MILLIS);
                if (emailDay != null && emailDay.count() >= settings.perEmailDay()) {
                    throw throttled(type, ipKey, emailKey, "EMAIL_DAY",
                            DAY_MILLIS - (now - emailDay.start()));
                }
            }
            long hourStart = ipKey == null ? 0L : increment(ipHourWindows, ipKey, now, settings.hourWindowMillis());
            long ipDayStart = ipKey == null ? 0L : increment(ipDayWindows, ipKey, now, DAY_MILLIS);
            long emailDayStart = emailKey == null ? 0L : increment(emailDayWindows, emailKey, now, DAY_MILLIS);
            if (log.isDebugEnabled()) {
                log.debug("验证码发信配额已预留，type={}，ip={}，email={}，ipHourCount={}，ipDayCount={}，emailDayCount={}",
                        type, ipKey, maskEmail(emailKey),
                        ipKey == null ? 0 : peekCount(ipHourWindows, ipKey),
                        ipKey == null ? 0 : peekCount(ipDayWindows, ipKey),
                        emailKey == null ? 0 : peekCount(emailDayWindows, emailKey));
            }
            return new SendTicket(ipKey, emailKey, hourStart, ipDayStart, emailDayStart);
        }
    }

    /**
     * 退还一次 {@link #reserve} 预留的配额（只退同一窗口内的计数；窗口已滚动时不会误扣新一轮）。
     * <p>
     * 用于 60s 冷却（429001）、发送失败（503001）等"未真正发信"的分支。
     */
    public void refund(SendTicket ticket, long now) {
        if (ticket == null) return;
        synchronized (lock) {
            if (ticket.ip() != null) {
                decrement(ipHourWindows, ticket.ip(), ticket.hourWindowStart(), now, settings.hourWindowMillis());
                decrement(ipDayWindows, ticket.ip(), ticket.ipDayWindowStart(), now, DAY_MILLIS);
            }
            if (ticket.email() != null) {
                decrement(emailDayWindows, ticket.email(), ticket.emailDayWindowStart(), now, DAY_MILLIS);
            }
            if (log.isDebugEnabled()) {
                log.debug("验证码发信配额已退还，ip={}，email={}", ticket.ip(), maskEmail(ticket.email()));
            }
        }
    }

    /**
     * 非抛异常版本的 {@link #reserve}（登录发信路径使用）：检查与扣减逻辑完全相同，
     * 任一维度超限时返回 {@code allowed=false} 与剩余毫秒，由 {@link LoginThrottleService}
     * 按既有 {@code SendOutcome} 语义处理（显式重发 → 429003；自动发信 → 401012 codeSent=false）。
     * <p>
     * 与 Register/ResetPassword 共用同一组 IP 短窗口 / IP 日 / 邮箱日计数器，
     * 因此登录发信同样计入"三种类型合计"的来源与邮箱日上限。
     */
    public Reservation tryReserve(VerifyCodeType type, String email, String ip, long now) {
        try {
            return new Reservation(reserve(type, email, ip, now), true, 0L);
        } catch (ApiException e) {
            return new Reservation(null, false, retryAfterMillis(e));
        }
    }

    /**
     * 从 429003 的 {@code data.retryAfterSeconds} 还原剩余毫秒（上取整后的秒 → 毫秒，供 SendResult 再取整）
     */
    private static long retryAfterMillis(ApiException e) {
        if (e.data() instanceof Map<?, ?> data && data.get("retryAfterSeconds") instanceof Number number) {
            return Math.max(1L, number.longValue()) * SECOND_MILLIS;
        }
        return SECOND_MILLIS;
    }

    private static ApiException throttled(VerifyCodeType type, String ip, String email, String dimension,
                                          long remainingMillis) {
        long retryAfterSeconds = ceilSeconds(remainingMillis);
        log.info("验证码发信配额超限，type={}，ip={}，email={}，维度={}，retryAfterSeconds={}",
                type, ip, maskEmail(email), dimension, retryAfterSeconds);
        Map<String, Object> data = new HashMap<>(2);
        data.put("retryAfterSeconds", retryAfterSeconds);
        return ApiException.withData(ErrorCode.LOGIN_IP_THROTTLED, data, ceilMinutes(remainingMillis));
    }

    /**
     * 取当前仍有效的窗口；已过期则移除并返回 null（调用方需持有 {@link #lock}）
     */
    private static Window active(Cache<String, Window> cache, String key, long now, long windowMillis) {
        Window window = cache.getIfPresent(key);
        if (window == null) return null;
        if (now - window.start() >= windowMillis) {
            cache.invalidate(key);
            return null;
        }
        return window;
    }

    /**
     * 窗口计数 +1（窗口不存在/已过期时以 now 开新窗口）并返回窗口起点（调用方需持有 {@link #lock}）
     */
    private static long increment(Cache<String, Window> cache, String key, long now, long windowMillis) {
        Window current = active(cache, key, now, windowMillis);
        long start = current == null ? now : current.start();
        int count = current == null ? 1 : current.count() + 1;
        cache.put(key, new Window(start, count));
        return start;
    }

    /**
     * 窗口计数 -1；仅当窗口未滚动且未过期时生效（调用方需持有 {@link #lock}）
     */
    private static void decrement(Cache<String, Window> cache, String key, long expectedStart, long now,
                                  long windowMillis) {
        Window window = cache.getIfPresent(key);
        if (window == null || window.start() != expectedStart) return;
        if (now - window.start() >= windowMillis) {
            cache.invalidate(key);
            return;
        }
        if (window.count() <= 0) return;
        cache.put(key, new Window(window.start(), window.count() - 1));
    }

    private static int peekCount(Cache<String, Window> cache, String key) {
        Window window = cache.getIfPresent(key);
        return window == null ? 0 : window.count();
    }

    private static long ceilSeconds(long millis) {
        return Math.max(1L, Math.ceilDiv(millis, SECOND_MILLIS));
    }

    private static long ceilMinutes(long millis) {
        return Math.max(1L, Math.ceilDiv(millis, MINUTE_MILLIS));
    }

    /**
     * IP 维度键：合法 IP 字面量（调用方已用 ClientIp.resolve 解析）；空/空白表示不按 IP 计数
     */
    private static String normalizeIp(String ip) {
        if (ip == null) return null;
        String trimmed = ip.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 邮箱维度键：trim + 小写归一（避免用大小写变体绕过每邮箱日上限；与 DB 邮箱列大小写不敏感一致）
     */
    private static String normalizeEmail(String email) {
        if (email == null) return null;
        String trimmed = email.trim();
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
    }

    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) return email;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
    }

    /**
     * 一次验证码发信预留的凭据（三种类型共用）：记录各维度预留时的窗口起点，退还时只扣同一窗口。
     */
    public record SendTicket(String ip, String email, long hourWindowStart, long ipDayWindowStart,
                             long emailDayWindowStart) {
    }

    /**
     * 预留结果（登录路径用，不抛异常）。
     *
     * @param ticket           成功时的预留凭据（allowed=false 时为 null）
     * @param allowed          是否成功占用（true 时三个维度均已 +1，未真正发信需 {@link #refund} 退还）
     * @param retryAfterMillis 超限时距可再发送的剩余毫秒（allowed=false 时有效）
     */
    public record Reservation(SendTicket ticket, boolean allowed, long retryAfterMillis) {
    }

    /**
     * 不可变窗口状态（受 {@link #lock} 保护）
     */
    private record Window(long start, int count) {
    }

    /**
     * 配额参数（毫秒换算；单测通过 {@link #from(VerifyCodeRateLimitProperties)} 验证默认值）
     */
    record Settings(int perIpHour, int perIpDay, int perEmailDay, long hourWindowMillis) {
    }
}
