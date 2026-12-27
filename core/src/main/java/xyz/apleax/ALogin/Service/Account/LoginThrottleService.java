package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Config.LoginThrottleProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.LoginThrottlePO;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Mapper.LoginThrottleMapper;
import xyz.apleax.ALogin.SQL.Service.ILoginThrottleService;
import xyz.apleax.ALogin.Util.VerifyCodeUtil;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 登录限流状态机（网页 + 游戏共享同一行计数，规格 §3.1/§3.2/§3.3/§3.4）。
 * <p>
 * <b>并发约定</b>：本类不做任何"先查后写覆盖"。账号级计数/锁定/挑战态/发信抢占全部落到
 * {@link LoginThrottleMapper} 的单条条件原子 UPDATE 上；IP 维度用 Caffeine 的
 * {@code asMap().compute} 做原子替换。因此并发命中同一账号时，计数不丢、最多只发一封信。
 * <p>
 * <b>时间来源</b>：一律取可注入的 {@link LongSupplier}（默认 {@link System#currentTimeMillis}，
 * 单测用 {@link #setClock(LongSupplier)} 换成假时钟），可在秒级验证 30 分钟窗口 / 10 分钟锁定 /
 * 60s 冷却 / 24h 日上限，不需要 sleep。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class LoginThrottleService {
    private static final long DAY_MILLIS = 24 * 60 * 60 * 1000L;
    private static final long MINUTE_MILLIS = 60 * 1000L;
    private static final long SECOND_MILLIS = 1000L;

    private final ILoginThrottleService throttleService;
    private final ThrottleSettings settings;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final Cache<@NotNull String, IpThrottleState> ipThrottleCache;
    private final Cache<@NotNull String, IpSendQuota> ipSendQuotaCache;
    private final LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;
    /**
     * B3-3：三种 VerifyCode 类型共用的 IP 短窗口发信配额（Register/ResetPassword 由配额服务预留，
     * 登录在本服务真正发信前预留），保证同一 IP 每小时发信不超过 per-ip-hour
     */
    private final VerifyCodeQuotaService verifyCodeQuotaService;
    /**
     * 时间来源：默认系统时钟，单测用 {@link #setClock(LongSupplier)} 注入假时钟（秒级验证 30 分钟窗口等）
     */
    private LongSupplier clock = System::currentTimeMillis;
    /**
     * 验证码邮件提交入口；生产走 {@link VerifyCodeUtil#sendAsync}，单测可替换以断言"只发一封"
     */
    private VerifyCodeSender verifyCodeSender = VerifyCodeUtil::sendAsync;

    public LoginThrottleService(@Ds("DataBase") ILoginThrottleService throttleService,
                                LoginThrottleProperties properties,
                                @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                                @Inject("IpThrottleCache") Cache<@NotNull String, IpThrottleState> ipThrottleCache,
                                @Inject("IpSendQuotaCache") Cache<@NotNull String, IpSendQuota> ipSendQuotaCache,
                                @Inject("VerifyCode") LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache,
                                VerifyCodeQuotaService verifyCodeQuotaService) {
        this.throttleService = throttleService;
        this.settings = from(properties);
        this.accountCache = accountCache;
        this.ipThrottleCache = ipThrottleCache;
        this.ipSendQuotaCache = ipSendQuotaCache;
        this.verifyCodeCache = verifyCodeCache;
        this.verifyCodeQuotaService = verifyCodeQuotaService;
    }

    /**
     * 把配置映射成限流参数（单独抽出来，便于单测直接验证默认值与单位换算）
     */
    static ThrottleSettings from(LoginThrottleProperties properties) {
        return new ThrottleSettings(
                properties.enabled(),
                properties.windowMinutes() * MINUTE_MILLIS,
                properties.maxFailures(),
                properties.lockMinutes() * MINUTE_MILLIS,
                properties.verifyGraceMinutes() * MINUTE_MILLIS,
                // 规格 §3.1 固定为 2：验证码通过后再错 2 次密码就锁 10 分钟（不在配置项里，避免被误调大）
                2,
                properties.codeResendSeconds() * SECOND_MILLIS,
                properties.dailyLimitPerAccount(),
                properties.dailyLimitPerIp(),
                properties.ipWindowMinutes() * MINUTE_MILLIS,
                properties.ipFailureThreshold(),
                properties.ipCooldownMinutes() * MINUTE_MILLIS);
    }

    /**
     * 单测注入假时钟（同包可见）
     */
    void setClock(LongSupplier clock) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * 单测替换邮件提交入口（同包可见）
     */
    void setVerifyCodeSender(VerifyCodeSender sender) {
        this.verifyCodeSender = sender == null ? VerifyCodeUtil::sendAsync : sender;
    }

    public static String maskEmail(String email) {
        if (email == null || email.isBlank()) return null;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static long ceilSeconds(long millis) {
        return Math.max(1L, Math.ceilDiv(millis, SECOND_MILLIS));
    }

    private static long ceilMinutes(long millis) {
        return Math.max(1L, Math.ceilDiv(millis, MINUTE_MILLIS));
    }

    /**
     * 判断异常链里是否有唯一键冲突（SQLState 23xxx）。并发首建行时用它区分"别人先插入了"和真实故障。
     */
    private static boolean isDuplicateKey(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if (state != null && state.startsWith("23")) return true;
            }
            if (c.getCause() == c) break;
        }
        return false;
    }

    private LoginThrottleMapper mapper() {
        // IRepository.getBaseMapper() 的静态返回类型是 BaseMapper<T>，实际实现（Solon 注入/单测 setBaseMapper）始终是 LoginThrottleMapper
        return (LoginThrottleMapper) throttleService.getBaseMapper();
    }

    private LoginThrottlePO find(String account) {
        return throttleService.getBaseMapper().selectOne(new LambdaQueryWrapper<LoginThrottlePO>()
                .eq(LoginThrottlePO::getAccount, account));
    }

    /**
     * 读行，并把"锁定已到期"的行按规格整行删除（含 fail_count，重新给 3 次机会）。
     * <p>
     * 删除同样带 {@code locked_until <= now} 守卫，并发下重复删除无副作用。
     */
    private LoginThrottlePO findFresh(String account, long now) {
        LoginThrottlePO row = find(account);
        if (row == null) return null;
        Long lockedUntil = row.getLockedUntil();
        if (lockedUntil != null && lockedUntil <= now) {
            mapper().deleteExpiredLock(account, now);
            return null;
        }
        return row;
    }

    private static boolean isChallengeRequired(LoginThrottlePO row) {
        Boolean required = row.getChallengeRequired();
        return required != null && required;
    }

    private static boolean isLocked(LoginThrottlePO row, long now) {
        Long lockedUntil = row.getLockedUntil();
        return lockedUntil != null && lockedUntil > now;
    }

    private boolean inGrace(LoginThrottlePO row, long now) {
        Long verifiedUntil = row.getVerifiedUntil();
        return isChallengeRequired(row) && verifiedUntil != null && verifiedUntil > now && !isLocked(row, now);
    }

    private String emailOf(String account) {
        try {
            AccountPO accountPO = accountCache.get(account);
            return accountPO == null ? null : accountPO.getEmail();
        } catch (RuntimeException e) {
            log.debug("查询账号邮箱失败，account={}: {}", account, e.getMessage());
            return null;
        }
    }

    /**
     * 重发冷却剩余毫秒（内部比较/占位用；进 {@code data.retryAfterSeconds} 前必须经 {@link #ceilSeconds(long)}）
     */
    private long resendCooldownRemainingMillis(LoginThrottlePO row, long now) {
        Long sentAt = row.getChallengeSentAt();
        if (sentAt == null) return 0L;
        return Math.max(0L, settings.resendCooldownMillis() - (now - sentAt));
    }

    /**
     * 401012 的 {@code data.retryAfterSeconds}：剩余冷却秒（向上取整，已冷却返回 0）。
     * <p>
     * 所有进 data 的时间一律是<b>秒</b>（规格 §5.2），内部毫秒必须在这里换算，避免把 59_000 直接塞给前端。
     */
    private long resendCooldownSeconds(LoginThrottlePO row, long now) {
        long remainingMillis = resendCooldownRemainingMillis(row, now);
        return remainingMillis <= 0 ? 0L : ceilSeconds(remainingMillis);
    }

    private long dailyAccountRemaining(LoginThrottlePO row, long now) {
        Long windowStart = row.getSendWindowStart();
        if (windowStart == null) return SECOND_MILLIS;
        return Math.max(SECOND_MILLIS, windowStart + DAY_MILLIS - now);
    }

    private long ipSendWindowRemaining(String ip, long now) {
        if (ip == null || ip.isBlank()) return SECOND_MILLIS;
        IpSendQuota quota = ipSendQuotaCache.getIfPresent(ip);
        if (quota == null) return SECOND_MILLIS;
        return Math.max(SECOND_MILLIS, quota.windowStart() + DAY_MILLIS - now);
    }

    /**
     * 构造带 email 与剩余时间的 error data。
     *
     * @param retryAfterSeconds <b>秒</b>（向上取整、非负），绝不允许毫秒
     */
    private static Map<String, Object> emailRetryData(String email, long retryAfterSeconds) {
        Map<String, Object> data = new HashMap<>(4);
        String masked = maskEmail(email);
        if (masked != null) data.put("email", masked);
        data.put("retryAfterSeconds", retryAfterSeconds);
        return data;
    }

    private ApiException challengeRequiredError(String email, long retryAfterSeconds) {
        Map<String, Object> data = emailRetryData(email, retryAfterSeconds);
        data.put("codeSent", false);
        return ApiException.withData(ErrorCode.LOGIN_CHALLENGE_REQUIRED, data);
    }

    /**
     * D-1：未注册/账号不存在时登录验证码请求的统一响应——复用 {@link #challengeRequiredError}，
     * 与"已注册但非挑战态"的 401012 逐字段一致（{@code data={email:掩码, codeSent:false,
     * retryAfterSeconds:0}}），不发信、不新增枚举面。由控制器在 accountIndex 查不到账号时抛出。
     */
    public ApiException challengeRequiredForUnknown(String email) {
        return challengeRequiredError(maskEmail(email), 0L);
    }

    private ApiException lockedError(long remainingMillis, String email) {
        Map<String, Object> data = emailRetryData(email, ceilSeconds(remainingMillis));
        return ApiException.withData(ErrorCode.LOGIN_LOCKED, data, ceilMinutes(remainingMillis));
    }

    private ApiException ipThrottledError(long remainingMillis) {
        Map<String, Object> data = new HashMap<>(2);
        data.put("retryAfterSeconds", ceilSeconds(remainingMillis));
        return ApiException.withData(ErrorCode.LOGIN_IP_THROTTLED, data, ceilMinutes(remainingMillis));
    }

    private void assertIpNotCooling(String ip, long now) {
        if (ip == null || ip.isBlank()) return;
        IpThrottleState state = ipThrottleCache.getIfPresent(ip);
        if (state == null) return;
        long remaining = state.coolingRemaining(now);
        if (remaining > 0) {
            log.debug("IP 冷却中，ip={}，剩余 {}ms", ip, remaining);
            throw ipThrottledError(remaining);
        }
    }

    private void recordIpFailure(String ip, long now) {
        if (ip == null || ip.isBlank()) return;
        ipThrottleCache.asMap().compute(ip, (key, previous) -> {
            IpThrottleState base = previous;
            if (base == null || now - base.windowStart() >= settings.ipWindowMillis()) {
                base = new IpThrottleState(now, 0, 0L);
            }
            int failures = base.failures() + 1;
            long coolingUntil = base.coolingUntil();
            if (failures >= settings.ipFailureLimit() && coolingUntil <= now) {
                coolingUntil = now + settings.ipCooldownMillis();
                log.warn("IP 密码失败达到阈值，进入冷却，ip={}，{}s 内 {} 次", ip,
                        settings.ipWindowMillis() / SECOND_MILLIS, failures);
            }
            return new IpThrottleState(base.windowStart(), failures, coolingUntil);
        });
    }

    /**
     * 原子占用一次 IP 发信配额（24h 窗口），超限返回 false
     */
    private boolean tryAcquireIpSendQuota(String ip, long now) {
        if (ip == null || ip.isBlank()) return true;
        boolean[] allowed = new boolean[1];
        ipSendQuotaCache.asMap().compute(ip, (key, previous) -> {
            IpSendQuota base = previous;
            if (base == null || now - base.windowStart() >= DAY_MILLIS) base = new IpSendQuota(now, 0);
            if (base.count() >= settings.dailyIpLimit()) {
                allowed[0] = false;
                return base;
            }
            allowed[0] = true;
            return new IpSendQuota(base.windowStart(), base.count() + 1);
        });
        return allowed[0];
    }

    /**
     * 退还 IP 发信配额（提交失败时调用；只在同一 24h 窗口内退）
     */
    private void refundIpSendQuota(String ip, long now) {
        if (ip == null || ip.isBlank()) return;
        ipSendQuotaCache.asMap().computeIfPresent(ip, (key, previous) -> {
            if (now - previous.windowStart() >= DAY_MILLIS || previous.count() <= 0) return previous;
            return new IpSendQuota(previous.windowStart(), previous.count() - 1);
        });
    }

    private String codeFor(String email) {
        return verifyCodeCache.get(new VerifyCodeKey(email, VerifyCodeType.LOGIN)).getVerifyCode();
    }

    private boolean submit(String email, String code) {
        try {
            return verifyCodeSender.send(email, code);
        } catch (RuntimeException e) {
            log.warn("验证码邮件提交异常，email={}: {}", email, e.getMessage());
            return false;
        }
    }

    /**
     * 抢占账号的发信窗口并提交邮件：
     * <ul>
     *     <li>B3-3（统一口径）：先占<b>共享发信配额</b>的 IP 短窗口 + IP 日 + 邮箱日三个维度
     *         （与 Register/ResetPassword 同一组计数器，跨三种类型合计受限）</li>
     *     <li>DB 原子 UPDATE 再抢 {@code challenge_sent_at}（同账号冷却内只放一封信）</li>
     *     <li>再占登录纵向自己的 24h IP 发信配额（{@code daily-limit-per-ip}=30/IP，二次防御）</li>
     *     <li>任一后续步骤未真正发信 → 退还全部预留计数（共享三维 + 二次防御计数），
     *         但保留冷却时间（失败后可重试，不消耗日上限）</li>
     * </ul>
     * <p>
     * 账号级 24h 发信上限仍由 {@code login_throttle.send_count}（{@code daily-limit-per-account}=10/账号）
     * 在 DB 上原子校验，语义不变；共享配额（{@link VerifyCodeQuotaService}）是跨类型的统一口径。
     */
    private SendResult tryClaimSend(String account, String email, String ip, long now) {
        if (email == null || email.isBlank()) {
            log.warn("账号无可用邮箱，无法发送登录验证码，account={}", account);
            return new SendResult(SendOutcome.SEND_FAILED, settings.resendCooldownMillis());
        }
        VerifyCodeQuotaService.Reservation reservation =
                verifyCodeQuotaService.tryReserve(VerifyCodeType.LOGIN, email, ip, now);
        if (!reservation.allowed()) {
            log.info("登录验证码发信被统一发信配额拦截，account={}，retryAfterSeconds={}",
                    account, ceilSeconds(reservation.retryAfterMillis()));
            return new SendResult(SendOutcome.DAILY_LIMIT, reservation.retryAfterMillis());
        }
        VerifyCodeQuotaService.SendTicket quotaTicket = reservation.ticket();
        int claimed = mapper().claimChallengeSend(account, now,
                settings.resendCooldownMillis(), DAY_MILLIS, settings.dailyAccountLimit());
        if (claimed == 0) {
            verifyCodeQuotaService.refund(quotaTicket, now);
            LoginThrottlePO row = find(account);
            if (row == null || !isChallengeRequired(row)) {
                return new SendResult(SendOutcome.NOT_CHALLENGE, 0L);
            }
            long cooldown = resendCooldownRemainingMillis(row, now);
            if (cooldown > 0) return new SendResult(SendOutcome.COOLDOWN, cooldown);
            return new SendResult(SendOutcome.DAILY_LIMIT, dailyAccountRemaining(row, now));
        }
        if (!tryAcquireIpSendQuota(ip, now)) {
            verifyCodeQuotaService.refund(quotaTicket, now);
            mapper().refundDailySend(account, now, now);
            return new SendResult(SendOutcome.DAILY_LIMIT, ipSendWindowRemaining(ip, now));
        }
        String code;
        try {
            code = codeFor(email);
        } catch (RuntimeException e) {
            log.warn("生成验证码失败，email={}: {}", email, e.getMessage());
            mapper().refundDailySend(account, now, now);
            refundIpSendQuota(ip, now);
            verifyCodeQuotaService.refund(quotaTicket, now);
            return new SendResult(SendOutcome.SEND_FAILED, settings.resendCooldownMillis());
        }
        if (!submit(email, code)) {
            mapper().refundDailySend(account, now, now);
            refundIpSendQuota(ip, now);
            verifyCodeQuotaService.refund(quotaTicket, now);
            return new SendResult(SendOutcome.SEND_FAILED, settings.resendCooldownMillis());
        }
        return new SendResult(SendOutcome.SENT, 0L);
    }

    /**
     * 登录验密前的准入判定：IP 冷却 → 账号锁定 → 挑战态。
     * <p>
     * 只读 + 清理过期锁定；不改计数。锁定到期时整行删除，重新给 3 次机会（规格 §3.1）。
     *
     * @throws ApiException 429003（IP 冷却）/ 429002（账号锁定）/ 401012（需要邮箱验证码）
     */
    public void assertPasswordAttempt(String account, LoginDevice device, String ip) {
        if (!settings.enabled() || account == null) return;
        long now = clock.getAsLong();
        assertIpNotCooling(ip, now);
        LoginThrottlePO row = findFresh(account, now);
        if (row == null) return;
        if (isLocked(row, now)) {
            throw lockedError(row.getLockedUntil() - now, emailOf(account));
        }
        if (!isChallengeRequired(row)) return;
        // 挑战态：游戏端一律不验密（规格 §3.2），网页端仅在码通过后的 10 分钟宽限期内允许验密
        // B5 三键：web_pc 与 web_mobile 都按网页端处理，仅 game（或 null/未知）走非网页分支
        if (device == null || !device.isWeb() || !inGrace(row, now)) {
            throw challengeRequiredError(emailOf(account), resendCooldownSeconds(row, now));
        }
    }

    /**
     * 记录一次密码错误（密码已被验证为错），并按状态机返回错误码。
     * <p>
     * 本方法<b>总是</b>以 {@link ApiException} 结束：401005（普通失败）/ 401012（触发挑战）/ 429002（锁定）。
     * 调用方直接让它冒泡即可，不要吞掉。
     * <p>
     * 这里是带"挑战态不验密、不计数"防御的兼容直调入口；真实登录/绑定流程通过准入后必须使用
     * {@link #recordAdmittedPasswordFailure}，否则并发在途失败会被挑战态二次判断误丢。
     *
     * @param account     账号
     * @param device      设备类型；非网页端（game，或 null/未知）第 3 次失败直接锁定，不进入挑战态
     * @param ip          客户端 IP（可为空，仅用于 IP 冷却）
     * @param accountType 登录方式（决定 401005 文案里的"邮箱/账号"）
     */
    public void recordPasswordFailure(String account, LoginDevice device, String ip, AccountType accountType) {
        AccountType type = accountType == null ? AccountType.EMAIL : accountType;
        if (account == null) throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        if (!settings.enabled()) throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        long now = clock.getAsLong();
        LoginThrottlePO row = findFresh(account, now);
        if (row != null && isChallengeRequired(row) && !inGrace(row, now)) {
            // 防御：正常流程中 assertPasswordAttempt 已拦截；这里不计数，保持"不验密、不计数"
            throw challengeRequiredError(emailOf(account), resendCooldownSeconds(row, now));
        }
        recordPasswordFailureAfterGuard(account, device, ip, type, now, row);
    }

    /**
     * 记录一次已通过 {@code assertPasswordAttempt} 准入的密码错误。
     * <p>
     * 并发中可能有多个请求在账号进入挑战态前都已通过准入并完成验密；它们都是真实的密码失败，
     * 必须全部计入，不能因二次读取时看到别的请求已置挑战态而丢弃。因此本入口不再做
     * "挑战态未验证就直接返回"的防御判断；该防御只属于未经过准入的
     * {@link #recordPasswordFailure} 直调。业务调用方必须先 assert，再调用本方法。
     * 本方法同样总是以 {@link ApiException} 结束。
     */
    public void recordAdmittedPasswordFailure(String account, LoginDevice device, String ip, AccountType accountType) {
        AccountType type = accountType == null ? AccountType.EMAIL : accountType;
        if (account == null) throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        if (!settings.enabled()) throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        long now = clock.getAsLong();
        LoginThrottlePO row = findFresh(account, now);
        recordPasswordFailureAfterGuard(account, device, ip, type, now, row);
    }

    /**
     * 已确认需要计入的密码失败：IP计数、宽限期分支或窗口原子累加，并给出本次响应。
     */
    private void recordPasswordFailureAfterGuard(String account, LoginDevice device, String ip, AccountType type,
                                                  long now, LoginThrottlePO row) {
        recordIpFailure(ip, now);
        if (row != null && inGrace(row, now)) {
            throw recordChallengeFailure(account, type, now);
        }
        int updated = mapper().incrementWindowFailure(account, now, settings.windowMillis());
        if (updated == 0) {
            boolean inserted = false;
            try {
                inserted = mapper().insertFirstFailure(account, now, ip) > 0;
            } catch (RuntimeException e) {
                if (!isDuplicateKey(e)) throw e;
                // 并发下别人先建了行：退化为下一次累加
            }
            if (!inserted) mapper().incrementWindowFailure(account, now, settings.windowMillis());
        }
        LoginThrottlePO after = find(account);
        int failCount = after == null || after.getFailCount() == null ? 1 : after.getFailCount();
        if (device != null && !device.isWeb() && failCount >= settings.challengeFailures()) {
            // 游戏端（game）：不进入挑战态，直接锁 10 分钟；web_pc/web_mobile 均走下方网页端挑战流程
            mapper().lockAfterWindowFailures(account, now, now + settings.lockMillis(),
                    settings.challengeFailures());
            LoginThrottlePO lockedRow = find(account);
            if (lockedRow != null && lockedRow.getLockedUntil() != null && lockedRow.getLockedUntil() > now) {
                throw lockedError(lockedRow.getLockedUntil() - now, emailOf(account));
            }
            // 行在并发中被清零/删除（例如同一瞬间重置密码）：这次失败按普通失败返回
            throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        }
        if (failCount >= settings.challengeFailures()) {
            mapper().markChallengeRequired(account, now);
            String email = emailOf(account);
            boolean codeSent = false;
            long retryAfterSeconds = 0L;
            if (email != null) {
                SendResult send = tryClaimSend(account, email, ip, now);
                codeSent = send.outcome() == SendOutcome.SENT;
                retryAfterSeconds = switch (send.outcome()) {
                    case SENT -> ceilSeconds(settings.resendCooldownMillis());
                    case COOLDOWN, SEND_FAILED, DAILY_LIMIT -> ceilSeconds(send.remainingMillis());
                    case NOT_CHALLENGE -> 0L;
                };
                if (!codeSent) {
                    log.warn("挑战态自动发信未送出，account={}，原因={}", account, send.outcome());
                }
            }
            Map<String, Object> data = emailRetryData(email, retryAfterSeconds);
            data.put("codeSent", codeSent);
            throw ApiException.withData(ErrorCode.LOGIN_CHALLENGE_REQUIRED, data);
        }
        throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
    }

    /**
     * 兼容游戏端（只会用邮箱登录）的三参重载
     */
    public void recordPasswordFailure(String account, LoginDevice device, String ip) {
        recordPasswordFailure(account, device, ip, AccountType.EMAIL);
    }

    /**
     * B3-2：记录一次"账号不存在"的登录失败——<b>只计入 IP 维度</b>（达到阈值同样进入 IP 冷却），
     * <b>绝不创建</b> {@code login_throttle} 行、不触发账号挑战/锁定。
     * <p>
     * 与已知账号的 IP 维度语义保持一致：冷却中先抛 429003（data.retryAfterSeconds）；
     * 本次失败达到阈值时只记日志，下一次请求开始返回 429003（与 {@link #recordPasswordFailure} 的 IP 冷却一致）。
     * 限流开关关闭 / 空 IP 时 no-op。
     *
     * @param ip 已解析的客户端 IP（可为空）
     * @throws ApiException 429003（IP 冷却中）
     */
    public void recordUnknownAccountFailure(String ip) {
        if (!settings.enabled() || ip == null || ip.isBlank()) return;
        long now = clock.getAsLong();
        assertIpNotCooling(ip, now);
        recordIpFailure(ip, now);
    }

    /**
     * 验证码通过后的密码失败：with_code_fail_count += 1，达到阈值锁定 10 分钟并清挑战态
     */
    private ApiException recordChallengeFailure(String account, AccountType type, long now) {
        int updated = mapper().incrementWithCodeFailure(account, now);
        LoginThrottlePO after = find(account);
        if (after == null) {
            // 行在并发中被删除（成功登录/重置解锁）：按普通失败处理，交给上层用 401005
            return ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        }
        if (isLocked(after, now)) {
            // 并发下别的请求已经锁定，直接报锁定
            return lockedError(after.getLockedUntil() - now, emailOf(account));
        }
        if (!isChallengeRequired(after)) {
            return ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        }
        int codeFails = after.getWithCodeFailCount() == null ? 0 : after.getWithCodeFailCount();
        if (codeFails >= settings.withCodeMaxFailures()) {
            mapper().lockAfterChallengeFailures(account, now, now + settings.lockMillis(),
                    settings.withCodeMaxFailures());
            LoginThrottlePO lockedRow = find(account);
            if (lockedRow != null && lockedRow.getLockedUntil() != null && lockedRow.getLockedUntil() > now) {
                return lockedError(lockedRow.getLockedUntil() - now, emailOf(account));
            }
            // 行在并发中被清零/删除：这次失败按普通失败返回
            return ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
        }
        if (updated == 0) {
            // 宽限期刚好过期（或状态被并发改写）：不再允许直接验密，回到挑战态
            return challengeRequiredError(emailOf(account), resendCooldownSeconds(after, now));
        }
        return ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, type.getValue());
    }

    /**
     * 校验登录验证码；通过后置 10 分钟宽限并把 with_code_fail_count 清零。
     * <p>
     * 行为约定（红队 A#6 修复）：
     * <ul>
     *     <li>非挑战态下出现 verify_code：直接忽略（规格 §3.1"忽略"），不消耗验证码、不报错；</li>
     *     <li>锁定态：<b>先抛 429002</b>，不校验也不消费验证码（规格 §3.1 锁定中不验密码）；</li>
     *     <li>码错/过期/已作废：抛 404003（失败计数语义由 {@link VerifyCodeUtil#validateVerifyCode} 负责）；</li>
     *     <li>两阶段消费：码校验通过后先写 DB 宽限，写成功才原子消费；DB 更新失败（并发解锁/锁定）时
     *         不消费码，并按当前状态抛 429002 或 401012，避免留下"码被消费但宽限未写"。</li>
     * </ul>
     *
     * @throws ApiException 429002（锁定）/ 404003（验证码错误）/ 401012（挑战态已被并发解除）
     */
    public void recordChallengeVerified(String account, String email, String verifyCode) {
        if (!settings.enabled() || account == null) return;
        long now = clock.getAsLong();
        LoginThrottlePO row = findFresh(account, now);
        if (row == null) return;
        String effectiveEmail = storedOrRequestEmail(account, email);
        // 锁定优先：锁定态不验码、不消费码；锁定 SQL 会清 challenge_required，必须先判锁定
        if (isLocked(row, now)) {
            throw lockedError(row.getLockedUntil() - now, effectiveEmail);
        }
        if (!isChallengeRequired(row)) return;
        if (effectiveEmail == null) throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);
        VerifyCodeKey key = new VerifyCodeKey(effectiveEmail, VerifyCodeType.LOGIN);
        // 第一阶段：只校验不消费（码错/作废抛 404003，码保留状态由 validate 的失败计数决定）
        if (VerifyCodeUtil.validateVerifyCode(verifyCodeCache, key, verifyCode)) {
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);
        }
        long verifiedUntil = now + settings.challengeGraceMillis();
        int updated = mapper().markChallengeVerified(account, now, verifiedUntil);
        if (updated == 0) {
            // 并发状态改写（被锁定/成功登录/重置解锁）：码不消费，按最新状态给错误码
            LoginThrottlePO latest = find(account);
            if (latest != null && isLocked(latest, now)) {
                throw lockedError(latest.getLockedUntil() - now, effectiveEmail);
            }
            throw challengeRequiredError(effectiveEmail,
                    latest == null ? 0L : resendCooldownSeconds(latest, now));
        }
        // 第二阶段：宽限已写入，再原子消费；并发双花时对方已消费同一码，宽限已按本次有效凭证写入，无需回滚
        if (!VerifyCodeUtil.consumeVerifyCode(verifyCodeCache, key, verifyCode)) {
            log.debug("验证码校验通过但消费时已被并发请求消费，account={}", account);
        }
    }

    /**
     * 登录挑战态统一以<b>账号存储邮箱</b>为准（DB 邮箱列大小写不敏感，请求头/请求体大小写不可靠），
     * 存储邮箱缺失时才回退请求参数。码 key、收件人、脱敏展示都必须走同一来源。
     */
    private String storedOrRequestEmail(String account, String requestEmail) {
        String stored = emailOf(account);
        if (stored != null && !stored.isBlank()) return stored;
        return requestEmail == null || requestEmail.isBlank() ? null : requestEmail;
    }

    /**
     * 仅做 IP 冷却判定（公开给 pepper-core：登录时应把 IP 冷却检查放在验证码校验之前，
     * 避免"码对了但 IP 冷却 429003 把码消费掉"）。
     * <p>
     * 关闭/空 IP 时 no-op；冷却中抛 429003（data.retryAfterSeconds 为剩余秒）。
     *
     * @param ip 已解析的客户端 IP（可为空）
     * @throws ApiException 429003（IP 冷却中）
     */
    public void assertIpNotCooling(String ip) {
        if (!settings.enabled() || ip == null || ip.isBlank()) return;
        assertIpNotCooling(ip, clock.getAsLong());
    }

    /**
     * 登录成功：删除该行（清零窗口计数、挑战态与锁定）。
     * <p>
     * 开关关闭时直接返回、不碰库：缺表环境（未手工建表/SQL Server）下成功登录不能因为清理限流行 500。
     */
    public void recordSuccess(String account) {
        if (!settings.enabled() || account == null) return;
        deleteRow(account);
    }

    /**
     * 重置密码成功等场景的解锁 + 清零（T10 钩子，由整合阶段在 ResetPasswordServiceImpl 成功路径调用）。
     * <p>
     * 开关关闭时直接返回、不碰库（理由同 {@link #recordSuccess(String)}）。
     */
    public void clear(String account) {
        if (!settings.enabled() || account == null) return;
        deleteRow(account);
    }

    private void deleteRow(String account) {
        int deleted = throttleService.getBaseMapper().delete(
                new LambdaQueryWrapper<LoginThrottlePO>().eq(LoginThrottlePO::getAccount, account));
        if (deleted > 0) log.debug("登录限流行已清除，account={}", account);
    }

    /**
     * 账号当前是否在挑战态（未锁定）。用于重发验证码前的准入判定。
     */
    public boolean isChallengeActive(String account) {
        if (!settings.enabled() || account == null) return false;
        long now = clock.getAsLong();
        LoginThrottlePO row = findFresh(account, now);
        if (row == null) return false;
        return isChallengeRequired(row) && !isLocked(row, now);
    }

    /**
     * 重发登录验证码（T9 入口，规格 §5.3）。
     *
     * @param account 账号
     * @param email   邮箱（用于生成/发送验证码）
     * @return 是否真的提交了一封邮件
     * @throws ApiException 401005（账号不存在，由调用方判定）/ 401012（非挑战态）/ 429002（锁定）/ 429001（60s 冷却）/ 429003（超日限）/ 503001（发送失败）
     */
    public boolean issueChallenge(String account, String email) {
        return issueChallenge(account, email, null);
    }

    /**
     * 重发登录验证码（带客户端 IP，用于 30 封/IP 的日上限）。
     * <p>
     * 邮箱一律以<b>账号存储邮箱</b>为准（码 key、收件人、脱敏展示同源）：请求里的 email 只做兜底，
     * 否则 DB 邮箱列大小写不敏感而 {@link VerifyCodeKey} 区分大小写，登录/重发大小写不一致时码会永远对不上。
     */
    public boolean issueChallenge(String account, String email, String ip) {
        if (account == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        long now = clock.getAsLong();
        String effectiveEmail = storedOrRequestEmail(account, email);
        if (!settings.enabled()) throw challengeRequiredError(effectiveEmail, 0L);
        LoginThrottlePO row = findFresh(account, now);
        // 锁定优先于挑战态（规格 §5.3：锁定 → 429002）：锁定 SQL 会清 challenge_required，
        // 若先判挑战态，锁定账号会永远落到 401012，429002 不可达
        if (row != null && isLocked(row, now)) {
            throw lockedError(row.getLockedUntil() - now, effectiveEmail);
        }
        if (row == null || !isChallengeRequired(row)) {
            throw challengeRequiredError(effectiveEmail, 0L);
        }
        SendResult send = tryClaimSend(account, effectiveEmail, ip, now);
        return switch (send.outcome()) {
            case SENT -> true;
            case COOLDOWN -> throw ApiException.withData(ErrorCode.VERIFY_CODE_FREQUENT,
                    ceilSeconds(send.remainingMillis()));
            case DAILY_LIMIT -> throw ApiException.withData(ErrorCode.LOGIN_IP_THROTTLED,
                    Map.of("retryAfterSeconds", ceilSeconds(send.remainingMillis())),
                    ceilMinutes(send.remainingMillis()));
            case NOT_CHALLENGE -> throw challengeRequiredError(effectiveEmail, 0L);
            case SEND_FAILED -> throw ApiException.of(ErrorCode.MAIL_SEND_FAILED);
        };
    }

    /**
     * 邮件提交入口（单测替换点）
     */
    @FunctionalInterface
    public interface VerifyCodeSender {
        /**
         * @return 是否成功提交发送（不代表已投递）
         */
        boolean send(String email, String verifyCode);
    }

    private enum SendOutcome {
        /**
         * 已提交一封
         */
        SENT,
        /**
         * 60s 冷却中
         */
        COOLDOWN,
        /**
         * 账号或 IP 的 24h 日上限
         */
        DAILY_LIMIT,
        /**
         * 非挑战态
         */
        NOT_CHALLENGE,
        /**
         * 生成或提交失败
         */
        SEND_FAILED
    }

    private record SendResult(SendOutcome outcome, long remainingMillis) {
    }

    /**
     * 限流参数（由配置映射；单测通过 {@link #from(LoginThrottleProperties)} 间接验证）
     */
    record ThrottleSettings(
            boolean enabled,
            long windowMillis,
            int challengeFailures,
            long lockMillis,
            long challengeGraceMillis,
            int withCodeMaxFailures,
            long resendCooldownMillis,
            int dailyAccountLimit,
            int dailyIpLimit,
            long ipWindowMillis,
            int ipFailureLimit,
            long ipCooldownMillis) {
    }
}
