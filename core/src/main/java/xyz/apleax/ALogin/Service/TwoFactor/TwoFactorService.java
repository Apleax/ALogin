package xyz.apleax.ALogin.Service.TwoFactor;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.util.RunnableEx;
import org.noear.solon.data.annotation.Ds;
import org.noear.solon.data.annotation.Transaction;
import org.noear.solon.data.tran.TranIsolation;
import org.noear.solon.data.tran.TranPolicy;
import org.noear.solon.data.tran.TranUtils;
import xyz.apleax.ALogin.Config.TwoFactorKeyProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Enum.TwoFactorStatus;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.AccountTwoFactorPO;
import xyz.apleax.ALogin.PO.TwoFactorEnrollmentPO;
import xyz.apleax.ALogin.SQL.Service.IAccountTwoFactorService;
import xyz.apleax.ALogin.SQL.Service.ITwoFactorEnrollmentService;
import xyz.apleax.ALogin.Service.Account.Argon2Gate;
import xyz.apleax.ALogin.Service.Account.LoginThrottleService;
import xyz.apleax.ALogin.Service.Account.LoginSessionCompleter;
import xyz.apleax.ALogin.Service.Account.PepperService;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.VO.TwoFactorSetupResponseVO;
import xyz.apleax.ALogin.VO.TwoFactorSetupVO;

import java.nio.charset.StandardCharsets;
import java.lang.annotation.Annotation;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * 双因素验证的业务编排：首次绑定/解绑、启用/暂停、密码登录挑战签发与第二步校验、防重放和会话撤销。
 *
 * <p>并发边界：账号级状态变更与“检查 2FA → 签发登录会话”共用 {@link AccountLockGuard}，
 * TOTP 时间步用数据库条件更新持久化；挑战、失败计数沿用当前单实例内存模型。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class TwoFactorService {
    public static final long SETUP_TTL_MILLIS = 10 * 60 * 1000L;
    private static final String PURPOSE_PENDING = "PENDING";
    private static final String PURPOSE_ACTIVE = "ACTIVE";

    private final IAccountTwoFactorService activeRepo;
    private final ITwoFactorEnrollmentService pendingRepo;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final EncryptorSelector encryptorSelector;
    private final PasswordEncryptor encryptor;
    private final PepperService pepper;
    private final Argon2Gate argon2Gate;
    private final TotpService totp;
    private final TwoFactorKeyService keys;
    private final LoginThrottleService throttle;
    private final TwoFactorKeyProperties properties;
    private final TwoFactorAttemptGuard attemptGuard;
    private final TwoFactorChallengeService challenges;
    private final AccountLockGuard accountLock;
    private final LoginSessionCompleter sessionCompleter;
    private final Clock clock;
    private final TransactionRunner transactionRunner;

    /**
     * 账号锁必须覆盖数据库提交：生产走 Solon 编程式事务，提交返回后才释放账号锁，最后才做内存/会话副作用。
     */
    @FunctionalInterface
    interface TransactionRunner {
        void run(RunnableEx action) throws Throwable;
    }

    private static final Transaction REQUIRED_TRANSACTION = new Transaction() {
        @Override
        public Class<? extends Annotation> annotationType() {
            return Transaction.class;
        }

        @Override
        public TranPolicy policy() {
            return TranPolicy.required;
        }

        @Override
        public TranIsolation isolation() {
            return TranIsolation.unspecified;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public String message() {
            return "";
        }
    };

    public TwoFactorService(@Ds("DataBase") IAccountTwoFactorService activeRepo,
                            @Ds("DataBase") ITwoFactorEnrollmentService pendingRepo,
                            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                            EncryptorSelector encryptorSelector,
                            @Inject("Algorithm") PasswordEncryptor encryptor,
                            PepperService pepper,
                            Argon2Gate argon2Gate,
                            TotpService totp,
                            TwoFactorKeyService keys,
                            LoginThrottleService throttle,
                            TwoFactorKeyProperties properties,
                            TwoFactorAttemptGuard attemptGuard,
                            TwoFactorChallengeService challenges,
                            AccountLockGuard accountLock,
                            LoginSessionCompleter sessionCompleter) {
        this(activeRepo, pendingRepo, accountCache, encryptorSelector, encryptor, pepper, argon2Gate,
                totp, keys, throttle, properties, attemptGuard, challenges, accountLock, sessionCompleter,
                Clock.systemUTC(), TwoFactorService::executeInTransaction);
    }

    /**
     * 测试用显式时钟；私有构造避免 Solon 在多个公开构造器之间误选，测试走 {@link #forTest}。
     */
    private TwoFactorService(IAccountTwoFactorService activeRepo,
                            ITwoFactorEnrollmentService pendingRepo,
                            LoadingCache<@NotNull String, AccountPO> accountCache,
                            EncryptorSelector encryptorSelector,
                            PasswordEncryptor encryptor,
                            PepperService pepper,
                            Argon2Gate argon2Gate,
                            TotpService totp,
                            TwoFactorKeyService keys,
                            LoginThrottleService throttle,
                            TwoFactorKeyProperties properties,
                            TwoFactorAttemptGuard attemptGuard,
                            TwoFactorChallengeService challenges,
                            AccountLockGuard accountLock,
                            LoginSessionCompleter sessionCompleter,
                            Clock clock,
                            TransactionRunner transactionRunner) {
        this.activeRepo = activeRepo;
        this.pendingRepo = pendingRepo;
        this.accountCache = accountCache;
        this.encryptorSelector = encryptorSelector;
        this.encryptor = encryptor;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
        this.totp = totp;
        this.keys = keys;
        this.throttle = throttle;
        this.properties = properties;
        this.attemptGuard = attemptGuard;
        this.challenges = challenges;
        this.accountLock = accountLock;
        this.sessionCompleter = sessionCompleter;
        this.clock = clock;
        this.transactionRunner = transactionRunner;
    }

    /**
     * 测试工厂：允许显式时钟与手动装配依赖；生产只使用公开的注入构造器。
     */
    public static TwoFactorService forTest(IAccountTwoFactorService activeRepo,
                                           ITwoFactorEnrollmentService pendingRepo,
                                           LoadingCache<@NotNull String, AccountPO> accountCache,
                                           EncryptorSelector encryptorSelector,
                                           PasswordEncryptor encryptor,
                                           PepperService pepper,
                                           Argon2Gate argon2Gate,
                                           TotpService totp,
                                           TwoFactorKeyService keys,
                                           LoginThrottleService throttle,
                                           TwoFactorKeyProperties properties,
                                           TwoFactorAttemptGuard attemptGuard,
                                           TwoFactorChallengeService challenges,
                                           AccountLockGuard accountLock,
                                           LoginSessionCompleter sessionCompleter,
                                           Clock clock) {
        return new TwoFactorService(activeRepo, pendingRepo, accountCache, encryptorSelector, encryptor, pepper,
                argon2Gate, totp, keys, throttle, properties, attemptGuard, challenges, accountLock, sessionCompleter,
                clock,
                action -> action.run());
    }

    private static void executeInTransaction(RunnableEx action) throws Throwable {
        TranUtils.execute(REQUIRED_TRANSACTION, action);
    }

    private void inTransaction(RunnableEx action) {
        try {
            transactionRunner.run(action);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("双因素事务执行失败", e);
        }
    }

    /**
     * 当前双因素生命周期状态（只读数据库，无长期缓存；任何变更后下一次请求立刻看到）。
     */
    public TwoFactorStatus status(String account) {
        if (account == null) return TwoFactorStatus.DISABLED;
        AccountTwoFactorPO active = activeRepo.getById(account);
        if (active == null) return TwoFactorStatus.DISABLED;
        return Boolean.FALSE.equals(active.getEnabled()) ? TwoFactorStatus.PAUSED : TwoFactorStatus.ENABLED;
    }

    /**
     * 是否正在强制登录双因素校验；已绑定但暂停返回 false。
     */
    public boolean isEnabled(String account) {
        return status(account) == TwoFactorStatus.ENABLED;
    }

    /**
     * 发起首次绑定。当前密码校验在锁外完成（含 Argon2），必须与登录共享账号/IP失败限流；
     * 不得把慢哈希包进账号锁或长事务。
     */
    public TwoFactorSetupResponseVO beginSetup(String account, TwoFactorSetupVO request, String realIp) {
        if (request == null || request.getPassword() == null || request.getPassword().isEmpty()) {
            throw ApiException.of(ErrorCode.CURRENT_PASSWORD_INVALID);
        }
        if (!ClientIp.isValid(realIp)) {
            log.warn("双因素绑定请求缺少合法客户端IP，已拒绝，len={}", realIp == null ? 0 : realIp.length());
            throw ApiException.of(ErrorCode.IP_UNAVAILABLE);
        }
        AccountPO accountPO = requireAccount(account);
        throttle.assertIpNotCooling(realIp);
        String verifyCode = request.getVerifyCode();
        if (verifyCode != null && !verifyCode.isBlank()) {
            throttle.recordChallengeVerified(account, accountPO.getEmail(), verifyCode);
        }
        throttle.assertPasswordAttempt(account, LoginDevice.WEB_PC, realIp);
        verifyCurrentPassword(account, accountPO, request.getPassword(), realIp);

        return accountLock.withLock(account, () -> {
            AccountTwoFactorPO active = activeRepo.getById(account);
            if (active != null) throw ApiException.of(ErrorCode.TWO_FACTOR_ALREADY_BOUND);

            String secret = totp.newSecret();
            String credentialId = UUID.randomUUID().toString();
            TwoFactorKeyService.EncryptedSecret sealed =
                    keys.encrypt(account, credentialId, PURPOSE_PENDING, secret);
            String label = accountPO.getEmail() == null ? account : accountPO.getEmail();
            String otpauthUri = totp.otpauthUri(properties.issuer(), label, secret);
            long now = clock.millis();
            long expiresAt = now + SETUP_TTL_MILLIS;
            TwoFactorEnrollmentPO pending = new TwoFactorEnrollmentPO();
            pending.setAccount(account);
            pending.setCredentialId(credentialId);
            pending.setSecretCiphertext(sealed.ciphertext());
            pending.setKeyVersion(sealed.keyVersion());
            pending.setCreatedAt(now);
            pending.setExpiresAt(expiresAt);
            try {
                if (!pendingRepo.saveOrUpdate(pending)) throw new IllegalStateException("保存待确认凭据未生效");
            } catch (RuntimeException e) {
                log.error("保存双因素待确认凭据失败，account={}", account, e);
                throw ApiException.of(ErrorCode.UPDATE_FAILED);
            }
            log.info("已生成双因素待确认凭据，account={}，expiresAt={}", account, expiresAt);
            return new TwoFactorSetupResponseVO(secret, otpauthUri, expiresAt);
        });
    }

    /**
     * 用待确认密钥校验动态码，成功后才首次开启。已有绑定（启用或暂停）拒绝覆盖，换绑须先解绑。
     */
    public void confirm(String account, String code) {
        accountLock.runLocked(account, () -> {
            MutationOutcome[] outcome = new MutationOutcome[1];
            // 锁 → 事务(提交/回滚) → 释放锁：其它密码登录不可能在提交前读到“尚未开启”。
            inTransaction(() -> outcome[0] = confirmInTransaction(account, code));
            switch (outcome[0]) {
                case APPLIED_FIRST -> {
                    // 仅提交成功后做内存计数/挑战/会话撤销；事务回滚不会留下这些副作用。
                    afterSecurityChange(account);
                    log.info("双因素验证已开启，account={}", account);
                }
                case INVALID -> {
                    retryIfLocked(account);
                    throw invalid();
                }
                case EXPIRED, NOT_FOUND -> throw invalid();
                case ALREADY_BOUND -> throw ApiException.of(ErrorCode.TWO_FACTOR_ALREADY_BOUND);
                default -> throw new IllegalStateException("未知双因素确认结果");
            }
        });
    }

    /**
     * 事务内确认绑定：过期待确认行删除后正常提交，随后外层再抛 401016（清理不再被异常回滚抵消）。
     */
    private MutationOutcome confirmInTransaction(String account, String code) {
        long now = clock.millis();
        TwoFactorEnrollmentPO pending = pendingRepo.getById(account);
        if (pending == null) return MutationOutcome.NOT_FOUND;
        // 已绑定优先于待确认行的过期状态：遗留/异常 pending 都必须清理并明确返回不可重复绑定，
        // 不能因它恰好过期而把“已绑定”误报成“动态码过期”。
        if (activeRepo.getById(account) != null) {
            pendingRepo.removeById(account);
            return MutationOutcome.ALREADY_BOUND;
        }
        if (pending.getExpiresAt() == null || pending.getExpiresAt() <= now) {
            pendingRepo.removeById(account);
            return MutationOutcome.EXPIRED;
        }
        attemptGuard.assertAllowed(account);
        String secret = keys.decrypt(account, pending.getCredentialId(), PURPOSE_PENDING,
                pending.getSecretCiphertext(), pending.getKeyVersion());
        OptionalLong matched = totp.verify(secret, code, -1L);
        if (matched.isEmpty()) {
            attemptGuard.recordFailure(account);
            return MutationOutcome.INVALID;
        }

        TwoFactorKeyService.EncryptedSecret activeSealed =
                keys.encrypt(account, pending.getCredentialId(), PURPOSE_ACTIVE, secret);
        AccountTwoFactorPO active = new AccountTwoFactorPO();
        active.setAccount(account);
        active.setCredentialId(pending.getCredentialId());
        active.setSecretCiphertext(activeSealed.ciphertext());
        active.setKeyVersion(activeSealed.keyVersion());
        active.setEnabled(true);
        active.setLastUsedStep(matched.getAsLong());
        active.setCreatedAt(now);
        active.setUpdatedAt(now);
        try {
            if (!activeRepo.saveOrUpdate(active)) throw new IllegalStateException("保存生效凭据未生效");
            if (!pendingRepo.removeById(account)) throw new IllegalStateException("待确认凭据未删除");
        } catch (RuntimeException e) {
            log.error("保存双因素生效凭据失败，account={}", account, e);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        return MutationOutcome.APPLIED_FIRST;
    }

    /**
     * 暂停或恢复双因素校验：保留绑定凭据，只切换 enabled。
     * 两种状态切换都必须验证当前生效动态码；提交并释放账号锁后再撤销其他会话、作废旧挑战。
     *
     * @param enabled false 暂停校验；true 用原绑定恢复启用
     */
    public void toggle(String account, Boolean enabled, String code) {
        if (enabled == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        accountLock.runLocked(account, () -> {
            MutationOutcome[] outcome = new MutationOutcome[1];
            inTransaction(() -> outcome[0] = toggleInTransaction(account, enabled, code));
            switch (outcome[0]) {
                case APPLIED_STATE_CHANGE -> {
                    afterSecurityChange(account);
                    log.info("双因素验证已{}，account={}", enabled ? "恢复启用" : "暂停", account);
                }
                case INVALID -> {
                    retryIfLocked(account);
                    throw invalid();
                }
                case NOT_FOUND -> throw ApiException.of(ErrorCode.TWO_FACTOR_NOT_BOUND);
                case STATE_INVALID -> throw ApiException.of(ErrorCode.TWO_FACTOR_STATE_INVALID);
                default -> throw new IllegalStateException("未知双因素启停结果");
            }
        });
    }

    private MutationOutcome toggleInTransaction(String account, boolean requestedEnabled, String code) {
        AccountTwoFactorPO active = activeRepo.getById(account);
        if (active == null) return MutationOutcome.NOT_FOUND;
        boolean currentlyEnabled = !Boolean.FALSE.equals(active.getEnabled());
        if (currentlyEnabled == requestedEnabled) return MutationOutcome.STATE_INVALID;
        attemptGuard.assertAllowed(account);
        String secret = keys.decrypt(account, active.getCredentialId(), PURPOSE_ACTIVE,
                active.getSecretCiphertext(), active.getKeyVersion());
        long lastUsed = active.getLastUsedStep() == null ? -1L : active.getLastUsedStep();
        OptionalLong matched = totp.verify(secret, code, lastUsed);
        if (matched.isEmpty()
                || !advanceStepAndSetEnabled(account, active.getCredentialId(), matched.getAsLong(), requestedEnabled)) {
            attemptGuard.recordFailure(account);
            return MutationOutcome.INVALID;
        }
        return MutationOutcome.APPLIED_STATE_CHANGE;
    }

    /**
     * 解绑：启用或暂停状态下都必须校验当前生效动态码；成功后才删除凭据，回到未绑定。
     * 提交并释放账号锁后再撤销其他会话、作废旧挑战。
     */
    public void unbind(String account, String code) {
        accountLock.runLocked(account, () -> {
            MutationOutcome[] outcome = new MutationOutcome[1];
            inTransaction(() -> outcome[0] = unbindInTransaction(account, code));
            switch (outcome[0]) {
                case APPLIED_UNBIND -> {
                    afterSecurityChange(account);
                    log.info("双因素验证已解绑，account={}", account);
                }
                case INVALID -> {
                    retryIfLocked(account);
                    throw invalid();
                }
                case NOT_FOUND -> throw ApiException.of(ErrorCode.TWO_FACTOR_NOT_BOUND);
                default -> throw new IllegalStateException("未知双因素解绑结果");
            }
        });
    }

    private MutationOutcome unbindInTransaction(String account, String code) {
        AccountTwoFactorPO active = activeRepo.getById(account);
        if (active == null) return MutationOutcome.NOT_FOUND;
        attemptGuard.assertAllowed(account);
        String secret = keys.decrypt(account, active.getCredentialId(), PURPOSE_ACTIVE,
                active.getSecretCiphertext(), active.getKeyVersion());
        long lastUsed = active.getLastUsedStep() == null ? -1L : active.getLastUsedStep();
        OptionalLong matched = totp.verify(secret, code, lastUsed);
        if (matched.isEmpty()) {
            attemptGuard.recordFailure(account);
            return MutationOutcome.INVALID;
        }
        try {
            if (!advanceStep(account, active.getCredentialId(), matched.getAsLong())) {
                attemptGuard.recordFailure(account);
                return MutationOutcome.INVALID;
            }
            if (!activeRepo.removeById(account)) throw new IllegalStateException("删除生效凭据未生效");
            pendingRepo.removeById(account);
        } catch (RuntimeException e) {
            log.error("解绑双因素验证写库失败，account={}", account, e);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        return MutationOutcome.APPLIED_UNBIND;
    }

    private enum MutationOutcome {
        APPLIED_FIRST, APPLIED_STATE_CHANGE, APPLIED_UNBIND, INVALID, EXPIRED, NOT_FOUND, ALREADY_BOUND, STATE_INVALID
    }

    /**
     * 密码校验通过后调用（调用方已持有账号锁）：已开启则只签发短期挑战，不创建 AToken。
     *
     * @return null 表示未开启，调用方按原逻辑完成登录；非 null 表示必须走第二步
     */
    public TwoFactorChallengeService.Issued issueChallengeIfEnabled(
            String account, AccountPO accountPO, LoginDevice device, boolean internalProxy,
            String realIp, AccountType accountType, String gameToken) {
        AccountTwoFactorPO active = activeRepo.getById(account);
        if (active == null || Boolean.FALSE.equals(active.getEnabled())) return null;
        LoginChallengeData data = new LoginChallengeData(account, active.getCredentialId(),
                passwordFingerprint(accountPO), device, internalProxy, realIp, accountType, gameToken);
        return challenges.issue(data);
    }

    /**
     * 第二步登录：校验挑战、账号口令版本、凭据代次、时间步与次数上限；全部通过才消费挑战并签发会话。
     */
    public SaTokenInfo verifyLogin(String challengeToken, String code) {
        LoginChallengeData snapshot = challenges.find(challengeToken);
        if (snapshot == null) throw invalid();
        return accountLock.withLock(snapshot.account(), () -> {
            LoginChallengeData data = challenges.find(challengeToken);
            if (data == null) throw invalid();
            attemptGuard.assertAllowed(data.account());

            AccountPO accountPO = accountCache.get(data.account());
            AccountTwoFactorPO active = activeRepo.getById(data.account());
            if (accountPO == null || active == null || Boolean.FALSE.equals(active.getEnabled())
                    || !active.getCredentialId().equals(data.credentialId())
                    || !passwordFingerprint(accountPO).equals(data.passwordFingerprint())) {
                challenges.consume(challengeToken);
                throw invalid();
            }

            String secret = keys.decrypt(data.account(), active.getCredentialId(), PURPOSE_ACTIVE,
                    active.getSecretCiphertext(), active.getKeyVersion());
            long lastUsed = active.getLastUsedStep() == null ? -1L : active.getLastUsedStep();
            OptionalLong matched = totp.verify(secret, code, lastUsed);
            if (matched.isEmpty()) {
                attemptGuard.recordFailure(data.account());
                challenges.recordFailure(challengeToken);
                retryIfLocked(data.account());
                throw invalid();
            }
            if (!advanceStep(data.account(), active.getCredentialId(), matched.getAsLong())) {
                attemptGuard.recordFailure(data.account());
                challenges.recordFailure(challengeToken);
                retryIfLocked(data.account());
                throw invalid();
            }
            if (!challenges.consume(challengeToken)) throw invalid();
            attemptGuard.recordSuccess(data.account());
            SaTokenInfo info = sessionCompleter.completePasswordLogin(data.account(),
                    data.accountType() == null ? AccountType.EMAIL : data.accountType(),
                    data.device() == null ? LoginDevice.WEB_PC : data.device(),
                    data.internalProxy(), data.realIp(), data.gameToken(), true);
            log.info("双因素验证通过并完成登录，account={}，device={}，loginMethod={}",
                    data.account(), data.device(), data.accountType());
            return info;
        });
    }

    /**
     * 游戏内第二步用来判断挑战是否仍存在（过期/已消费/凭据失效返回 false），不暴露令牌或失败细分。
     */
    public boolean isLoginChallengeActive(String challengeToken) {
        return challenges.find(challengeToken) != null;
    }

    private boolean advanceStep(String account, String credentialId, long step) {
        LambdaUpdateWrapper<AccountTwoFactorPO> update = new LambdaUpdateWrapper<AccountTwoFactorPO>()
                .set(AccountTwoFactorPO::getLastUsedStep, step)
                .set(AccountTwoFactorPO::getUpdatedAt, clock.millis())
                .eq(AccountTwoFactorPO::getAccount, account)
                .eq(AccountTwoFactorPO::getCredentialId, credentialId)
                .and(w -> w.isNull(AccountTwoFactorPO::getLastUsedStep)
                        .or().lt(AccountTwoFactorPO::getLastUsedStep, step));
        return activeRepo.update(update);
    }

    /**
     * 原子消费 TOTP 时间步并切换启停标志：同码重放、旧凭据并发写或状态已被并发修改时条件更新返回 false。
     */
    private boolean advanceStepAndSetEnabled(String account, String credentialId, long step, boolean enabled) {
        LambdaUpdateWrapper<AccountTwoFactorPO> update = new LambdaUpdateWrapper<AccountTwoFactorPO>()
                .set(AccountTwoFactorPO::getLastUsedStep, step)
                .set(AccountTwoFactorPO::getEnabled, enabled)
                .set(AccountTwoFactorPO::getUpdatedAt, clock.millis())
                .eq(AccountTwoFactorPO::getAccount, account)
                .eq(AccountTwoFactorPO::getCredentialId, credentialId)
                .and(w -> w.isNull(AccountTwoFactorPO::getLastUsedStep)
                        .or().lt(AccountTwoFactorPO::getLastUsedStep, step));
        return activeRepo.update(update);
    }

    private void retryIfLocked(String account) {
        attemptGuard.assertAllowed(account);
    }

    private void afterSecurityChange(String account) {
        attemptGuard.recordSuccess(account);
        challenges.invalidateAccount(account);
        revokeOtherSessions(account);
    }

    /**
     * 撤销该账号除当前请求外的全部 AToken（包括 game 键）；当前浏览器会话保留。
     */
    private void revokeOtherSessions(String account) {
        try {
            String current = StpUtil.getTokenValue();
            if (current == null || current.isBlank()) return;
            for (String token : StpUtil.getTokenValueListByLoginId(account)) {
                if (!current.equals(token)) StpUtil.logoutByTokenValue(token);
            }
        } catch (RuntimeException e) {
            log.error("双因素安全设置变更后撤销其他会话失败，account={}", account, e);
        }
    }

    private void verifyCurrentPassword(String account, AccountPO accountPO, String rawPassword, String realIp) {
        if (rawPassword == null || rawPassword.isEmpty()) throw ApiException.of(ErrorCode.CURRENT_PASSWORD_INVALID);
        String storedPassword = accountPO.getPassword();
        String storedSalt = accountPO.getSalt();
        if (storedPassword == null || storedSalt == null) {
            throw ApiException.of(ErrorCode.CURRENT_PASSWORD_INVALID);
        }
        Integer pepperVersion = accountPO.getPepperVersion();
        if (pepperVersion != null && !pepper.isKnown(pepperVersion)) {
            throw ApiException.withData(ErrorCode.PEPPER_VERSION_EXPIRED, Map.of("resetRequired", true));
        }
        byte[] pepperSecret = pepperVersion == null ? null : pepper.secret(pepperVersion);
        PasswordEncryptor chosen = encryptor;
        String algorithm = accountPO.getAlgorithm();
        if (algorithm != null && !algorithm.isBlank()) {
            chosen = encryptorSelector.select(algorithm);
            if (chosen == null) throw ApiException.of(ErrorCode.ALGORITHM_UNAVAILABLE);
        }
        PasswordEncryptor actual = chosen;
        byte[] secret = pepperSecret;
        String hashed = secret == null
                ? argon2Gate.call(() -> actual.encrypt(rawPassword, storedSalt))
                : argon2Gate.call(() -> actual.encrypt(rawPassword, storedSalt, secret));
        if (hashed == null || !MessageDigest.isEqual(storedPassword.getBytes(StandardCharsets.UTF_8),
                hashed.getBytes(StandardCharsets.UTF_8))) {
            throw recordSetupPasswordFailure(account, realIp);
        }
        throttle.recordSuccess(account);
    }

    /**
     * 当前密码错误复用登录限流状态机：普通失败仍对 Setup 返回 401017；挑战、锁定与 IP 冷却原样上抛。
     */
    private ApiException recordSetupPasswordFailure(String account, String realIp) {
        try {
            throttle.recordAdmittedPasswordFailure(account, LoginDevice.WEB_PC, realIp, AccountType.EMAIL);
        } catch (ApiException e) {
            if (e.errorCode() == ErrorCode.CREDENTIAL_MISMATCH) {
                return ApiException.of(ErrorCode.CURRENT_PASSWORD_INVALID);
            }
            throw e;
        }
        return ApiException.of(ErrorCode.CURRENT_PASSWORD_INVALID);
    }

    private AccountPO requireAccount(String account) {
        AccountPO po = accountCache.get(account);
        if (po == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        return po;
    }

    /**
     * 账号口令凭据版本的不可逆摘要；用于识别挑战签发后的密码重置/哈希升级，不保存密码。
     */
    static String passwordFingerprint(AccountPO po) {
        String material = String.join("\u0000",
                nullToEmpty(po.getPassword()), nullToEmpty(po.getSalt()),
                nullToEmpty(po.getAlgorithm()), po.getPepperVersion() == null ? "" : po.getPepperVersion().toString());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static ApiException invalid() {
        return ApiException.of(ErrorCode.TWO_FACTOR_INVALID);
    }
}
