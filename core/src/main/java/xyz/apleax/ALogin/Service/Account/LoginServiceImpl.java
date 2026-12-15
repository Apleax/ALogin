package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.Dami;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.BO.LoginBO;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * 登录服务
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("account")
public class LoginServiceImpl {
    /**
     * 升级目标算法：pepper 只与 Argon2 组合
     */
    private static final String ALGORITHM_ARGON2 = "ARGON2";

    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;

    private final PasswordEncryptor encryptor;

    private final EncryptorSelector selector;

    private final PepperService pepper;

    private final Argon2Gate argon2Gate;

    private final LoginThrottleService throttle;

    private final PepperUpgradeWriter pepperUpgradeWriter;

    public LoginServiceImpl(
            @Ds("DataBase") IAccountService accountService,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
            @Inject("Algorithm") PasswordEncryptor encryptor,
            EncryptorSelector selector,
            PepperService pepper,
            Argon2Gate argon2Gate,
            LoginThrottleService throttle,
            PepperUpgradeWriter pepperUpgradeWriter) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.encryptor = encryptor;
        this.selector = selector;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
        this.throttle = throttle;
        this.pepperUpgradeWriter = pepperUpgradeWriter;
    }

    /**
     * 登录；免密快捷路径仅在"会话归属该账号 + 同 IP + 同设备"时生效（防止同 IP 下借他人会话冒充登录，
     * 也避免把网页会话的 token 当作进服凭证复用）。
     * <p>
     * device 是 Sa-Token 的设备（终端）维度，不是登录凭证类型：{@code is-concurrent=false} 时只顶掉同 device
     * 的旧会话。登录方式（email/account/...）写入 Token-Session 的 loginMethod，仅作审计。
     * <p>
     * 刻意<b>不加</b> {@code @Transaction}（规格 §3.6/T0）：失败登录抛 {@link ApiException} 会被 Solon 事务回滚，
     * 导致限流计数类写入丢失；且事务从首次 DB 访问起持有连接直到方法结束，包含 Argon2（约 300ms）时
     * 20 个连接会被打满（压测 c=50 出现 active=20/waiting=27 → 500001）。方法内独立的写入只有 lastLoginIp
     * 与 pepper 升级两条单条 UPDATE，本身各自原子。
     */
    public SaTokenInfo login(LoginBO loginBO, String token) {
        if (loginBO == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        AccountType accountType = loginBO.getAccount_type();
        if (accountType == null) throw ApiException.of(ErrorCode.LOGIN_TYPE_MISSING);
        if (accountType == AccountType.UUID) {
            log.debug("拒绝 UUID 登录尝试，realIp={}", loginBO.getReal_ip());
            throw ApiException.of(ErrorCode.LOGIN_TYPE_UNSUPPORTED);
        }
        LoginDevice device = loginBO.getDevice() == null ? LoginDevice.WEB : loginBO.getDevice();
        String rawPassword = loginBO.getPassword();
        if (rawPassword == null || rawPassword.isEmpty()) throw ApiException.of(ErrorCode.PASSWORD_EMPTY);
        String realIp = loginBO.getReal_ip();
        if (!ClientIp.isValid(realIp)) {
            log.warn("登录请求携带缺失或非法的 real_ip，已拒绝，len={}", realIp == null ? 0 : realIp.length());
            throw ApiException.of(ErrorCode.IP_UNAVAILABLE);
        }

        String account = getAccountId(loginBO, accountType);
        if (account == null) {
            log.debug("登录失败：账号不存在，type={}, realIp={}", accountType, realIp);
            throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, accountType.getValue());
        }
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, accountType.getValue());

        String currentLoginId = StpUtil.isLogin() ? StpUtil.getLoginIdAsString() : null;
        if (account.equals(currentLoginId)) {
            String storedIp = accountPO.getLastLoginIp();
            if (storedIp != null && storedIp.equals(realIp) && device.getKey().equals(StpUtil.getLoginDeviceType())) {
                StpUtil.updateLastActiveToNow();
                SaTokenInfo tokenInfo = StpUtil.getTokenInfo();
                dispatchLoginEvent(account, token, tokenInfo.getTokenValue());
                log.info("登录成功，email={}, mcUuid={}, loginMethod={}, device={}（复用当前会话）",
                        accountPO.getEmail(), accountPO.getMcUuid(), accountType.getKey(), device.getKey());
                return tokenInfo;
            }
            if (storedIp != null && storedIp.equals(realIp)) {
                log.info("当前会话 device={} 与本次登录 device={} 不一致，为 {} 端新建会话，account={}",
                        StpUtil.getLoginDeviceType(), device.getKey(), device.getValue(), account);
            } else {
                log.warn("检测到异地登录，废弃当前 token，account={}, oldIp={}, newIp={}",
                        account, storedIp, realIp);
                StpUtil.logout();
            }
        }

        String storedPassword = accountPO.getPassword();
        String storedSalt = accountPO.getSalt();
        if (storedPassword == null || storedSalt == null) {
            log.warn("账号 [{}] 密码或盐值缺失，无法登录", account);
            throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, accountType.getValue());
        }

        // ===== 登录限流状态机（规格 §3.1）：验证码 → 准入 → 验密 → 失败计数/成功清零 =====
        // 会话复用快捷分支在上面已 return，按规格不触发限流与 pepper 校验。
        // 红队 A#6：IP 冷却检查必须放在验证码校验之前，否则"码是对的但 IP 冷却 429003"会把码消费掉。
        throttle.assertIpNotCooling(realIp);
        String verifyCode = loginBO.getVerify_code();
        if (verifyCode != null && !verifyCode.isBlank()) {
            // 非挑战态由限流服务忽略；挑战态下码错/过期抛 404003（不计入锁定）
            throttle.recordChallengeVerified(account, accountPO.getEmail(), verifyCode);
        }
        // 挑战态无码 → 401012；锁定 → 429002；IP 冷却 → 429003
        throttle.assertPasswordAttempt(account, device, realIp);

        // pepper 版本校验：版本已被移除（超过 180 天保留期 / 文件回滚 / 多实例不一致）→ 401014，
        // 不计失败、不锁定、不验密（规格 §3.5）
        Integer pepperVersion = accountPO.getPepperVersion();
        if (pepperVersion != null && !pepper.isKnown(pepperVersion)) {
            log.warn("账号 [{}] 的 pepper 版本 [{}] 已不可用，拒绝登录并要求重置密码", account, pepperVersion);
            throw ApiException.withData(ErrorCode.PEPPER_VERSION_EXPIRED, Map.of("resetRequired", true));
        }
        // 注意：只要账号记录了 pepper 版本就必须用文件里的 secret 验证，与 enabled 开关无关
        // （规格 §3.5 回滚条款：关闭 pepper 后已有版本仍要能登录，否则回滚会把已升级用户锁死）
        byte[] pepperSecret = pepperVersion == null ? null : pepper.secret(pepperVersion);

        String storedAlgorithm = accountPO.getAlgorithm();
        PasswordEncryptor actualEncryptor;
        if (storedAlgorithm == null || storedAlgorithm.isBlank()) {
            log.debug("账号 [{}] 未记录加密算法，使用默认算法 {}", account, encryptor.algorithmName());
            actualEncryptor = encryptor;
        } else {
            actualEncryptor = selector.select(storedAlgorithm);
            if (actualEncryptor == null) {
                log.error("账号 [{}] 使用的加密算法 [{}] 已不可用，无法登录", account, storedAlgorithm);
                throw ApiException.of(ErrorCode.ALGORITHM_UNAVAILABLE);
            }
        }
        String hashed = hash(actualEncryptor, rawPassword, storedSalt, pepperSecret);
        if (!storedPassword.equals(hashed)) {
            log.debug("登录失败：密码错误，account={}", account);
            // 由限流服务决定错误码并落计数：普通失败 401005；第 3 次 401012（并发码）；锁定 429002。
            // 契约上该方法总是抛异常，让它冒泡。
            throttle.recordPasswordFailure(account, device, realIp, accountType);
            // 防御：若实现被改成不抛，仍按 401005 失败，绝不落到成功路径
            throw ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, accountType.getValue());
        }

        // 密码正确：先删除限流行（清零窗口计数/挑战态/锁定，规格 §3.1），再做 best-effort 的 pepper 升级
        throttle.recordSuccess(account);

        // 密码正确：pepper/算法懒升级（best-effort，写库失败允许登录、下次重试；
        // 红队 A#1：升级用 CAS 守卫，登录期间密码被重置时放弃升级、保留新密码）
        upgradePepperIfNeeded(account, rawPassword, storedPassword, storedSalt, pepperVersion, storedAlgorithm);

        if (device == LoginDevice.BEDROCK) {
            // 基岩版这次请求由 Geyser 扩展代发（device 只有在 X-ALogin-Key 校验通过时才会是 BEDROCK），
            // 因此 real_ip 是扩展所在机器而不是玩家：写进 lastLoginIp 会污染数据，
            // 也会给"同 IP 复用当前会话"的免密快捷路径一个假判据，这里只记日志不落库
            log.info("基岩版登录由扩展代发，跳过 lastLoginIp 更新，account={}, real_ip={}", account, realIp);
        } else {
            boolean updated = accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getLastLoginIp, realIp)
                    .eq(AccountPO::getAccount, account));
            if (!updated) {
                log.error("更新最后登录 IP 失败，拒绝登录，account={}", account);
                throw ApiException.of(ErrorCode.LOGIN_PERSIST_FAILED);
            }
            accountCache.invalidate(account);
        }

        StpUtil.login(account, device.getKey());
        StpUtil.getTokenSession().set("loginMethod", accountType.getKey());
        log.info("登录成功，email={}, mcUuid={}, loginMethod={}, device={}",
                accountPO.getEmail(), accountPO.getMcUuid(), accountType.getKey(), device.getKey());
        SaTokenInfo tokenInfo = StpUtil.getTokenInfo();
        // 本次登录刚生成的 token 随事件下发，避免下游按 account 反查"最后一个 token"取错端
        dispatchLoginEvent(account, token, tokenInfo.getTokenValue());
        return tokenInfo;
    }

    /**
     * 在 Argon2 闸门内完成验密：{@code pepperSecret=null} 时走旧两参哈希（旧 SHA/无 pepper 账号）
     */
    private String hash(PasswordEncryptor actualEncryptor, String rawPassword, String salt, byte[] pepperSecret) {
        if (pepperSecret == null) {
            return argon2Gate.call(() -> actualEncryptor.encrypt(rawPassword, salt));
        }
        return argon2Gate.call(() -> actualEncryptor.encrypt(rawPassword, salt, pepperSecret));
    }

    /**
     * 密码正确后的 pepper 懒升级（规格 §3.5 / §8.2#2/#4）：旧哈希（无 pepper、版本落后、非 ARGON2）
     * 用 current secret 重算，经 {@link PepperUpgradeWriter} 的 CAS 守卫回写（红队 A#1）。
     * <p>
     * 写库失败只 WARN，本次登录照常放行，下次登录重试；升级的第二次哈希重新获取闸门许可（不嵌套）。
     * 若 CAS 0 行（登录期间密码已被 {@code ResetPassword} 修改），放弃升级并保留新密码，登录继续成功。
     */
    private void upgradePepperIfNeeded(String account, String rawPassword, String expectedPassword,
                                       String expectedSalt, Integer pepperVersion, String storedAlgorithm) {
        if (!pepper.enabled()) return;
        int currentVersion = pepper.current();
        if (pepperVersion != null && pepperVersion == currentVersion
                && ALGORITHM_ARGON2.equalsIgnoreCase(storedAlgorithm)) {
            return;
        }
        PasswordEncryptor argon2 = selector.select(ALGORITHM_ARGON2);
        if (argon2 == null) {
            log.warn("pepper 升级跳过：未注册 Argon2 加密器，account={}", account);
            return;
        }
        byte[] currentSecret = pepper.secret(currentVersion);
        if (currentSecret == null) {
            log.warn("pepper 升级跳过：current 版本 {} 的 secret 不存在，account={}", currentVersion, account);
            return;
        }
        String newSalt = RandomStringUtils.generateLowerUpper(32);
        String newHash;
        try {
            newHash = argon2Gate.call(() -> argon2.encrypt(rawPassword, newSalt, currentSecret));
        } catch (ApiException e) {
            if (e.errorCode() == ErrorCode.LOGIN_BUSY) {
                log.warn("pepper 升级重哈希排队超时，本次跳过升级仍允许登录，account={}", account);
                return;
            }
            throw e;
        } catch (RuntimeException e) {
            log.warn("pepper 升级重哈希失败，本次跳过升级，account={}: {}", account, e.toString());
            return;
        }
        boolean upgraded;
        try {
            // CAS：WHERE account=? AND password=? AND salt=? AND pepper_version [IS NULL|=?]
            upgraded = pepperUpgradeWriter.casUpgrade(account, expectedPassword, expectedSalt, pepperVersion,
                    newHash, newSalt, ALGORITHM_ARGON2, currentVersion);
        } catch (RuntimeException e) {
            log.warn("pepper 升级写库失败，本次仍允许登录（下次登录重试），account={}: {}", account, e.toString());
            return;
        }
        if (upgraded) {
            log.info("账号 [{}] 的密码哈希已升级到 Argon2+pepper（版本 {}）", account, currentVersion);
        }
    }

    private void dispatchLoginEvent(String account, String token, String sessionToken) {
        if (token == null) return;
        Map<String, String> payload = new HashMap<>();
        payload.put("account", account);
        payload.put("token", token);
        if (sessionToken != null && !sessionToken.isBlank()) payload.put("sessionToken", sessionToken);
        // B2-1 / A06：登录接口（账号密码/基岩密钥/进服链接带 token）是合法放行生产者，显式确认
        payload.put("confirmed", "true");
        Dami.bus().send("LoginEvent", payload);
    }

    private String getAccountId(LoginBO loginBO, AccountType accountType) {
        String identifier = switch (accountType) {
            case EMAIL -> loginBO.getEmail();
            case ACCOUNT -> loginBO.getAccount();
            case QQ_ACCOUNT -> loginBO.getQq_account();
            case UUID, PREMIUM_UUID, BEDROCK_XUID -> null;
        };
        if (identifier == null || identifier.isBlank()) return null;
        return accountIndexCache.get(new AccountIndexCache(accountType, identifier));
    }
}
