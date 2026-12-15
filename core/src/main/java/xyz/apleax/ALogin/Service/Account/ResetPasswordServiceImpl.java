package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.MailUtil;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import static xyz.apleax.ALogin.Util.VerifyCodeUtil.consumeVerifyCode;
import static xyz.apleax.ALogin.Util.VerifyCodeUtil.validateVerifyCode;

/**
 * 重置密码服务
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("account")
public class ResetPasswordServiceImpl {
    private static final String ALGORITHM_ARGON2 = "ARGON2";

    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final PasswordEncryptor encryptor;
    private final EncryptorSelector selector;
    private final PepperService pepper;
    private final Argon2Gate argon2Gate;
    private final LoginThrottleService throttle;
    private final LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;

    public ResetPasswordServiceImpl(
            @Ds("DataBase") IAccountService accountService,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
            @Inject("VerifyCode") LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache,
            @Inject("Algorithm") PasswordEncryptor encryptor,
            EncryptorSelector selector,
            PepperService pepper,
            Argon2Gate argon2Gate,
            LoginThrottleService throttle) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.verifyCodeCache = verifyCodeCache;
        this.encryptor = encryptor;
        this.selector = selector;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
        this.throttle = throttle;
    }

    /**
     * 重置密码：验证码通过后更新密码/盐/算法，强制登出所有会话，并发送通知邮件。
     * <p>
     * 红队 A#1：<b>不再包 {@code @Transaction}</b>——密码更新是单条自动提交的 UPDATE，
     * 提交之后再失效 AccountCache / 清限流行，避免"缓存已失效但事务未提交"的窗口被并发登录读到旧行。
     * <p>
     * 红队 A#6：验证码两阶段消费——先 validate（不消费），哈希与 UPDATE 前再 consume；
     * Argon2 闸门 429004 等失败不会把码吃掉。
     *
     * @param email        邮箱
     * @param verify_code  验证码
     * @param new_password 新密码
     */
    public void resetPassword(String email, String verify_code, String new_password) {
        if (email == null || email.isBlank()) throw ApiException.of(ErrorCode.EMAIL_EMPTY);
        if (new_password == null || new_password.isEmpty()) throw ApiException.of(ErrorCode.NEW_PASSWORD_EMPTY);

        VerifyCodeKey verifyCodeKey = new VerifyCodeKey(email, VerifyCodeType.RESET_PASSWORD);
        // 两阶段消费第 1 步：只校验不消费（红队 A#6）
        if (validateVerifyCode(verifyCodeCache, verifyCodeKey, verify_code))
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);

        // 红队 A#7：pepper 启用时新密码必须用 Argon2（带 secret），不能沿用 SHA 系默认算法
        PasswordEncryptor hasher = selectHasher();

        // 重置：启用 pepper 时用 current secret 计算哈希并写版本；关闭时写 NULL（与规格 §3.5 一致）
        int pepperVersion = -1;
        byte[] pepperSecret = null;
        if (pepper.enabled()) {
            int currentVersion = pepper.current();
            byte[] secret = pepper.secret(currentVersion);
            if (secret == null) {
                log.warn("pepper current 版本 {} 的 secret 缺失，本次重置不写 pepper，email={}", currentVersion, email);
            } else {
                pepperVersion = currentVersion;
                pepperSecret = secret;
            }
        }

        String salt = RandomStringUtils.generateLowerUpper(32);
        byte[] hashSecret = pepperSecret;
        String password = hashSecret == null
                ? argon2Gate.call(() -> hasher.encrypt(new_password, salt))
                : argon2Gate.call(() -> hasher.encrypt(new_password, salt, hashSecret));
        String algorithm = hasher.algorithmName();

        // 两阶段消费第 2 步：UPDATE 之前原子消费；消费失败（并发/已用）→ 404003 且不改密码
        if (!consumeVerifyCode(verifyCodeCache, verifyCodeKey, verify_code)) {
            log.warn("重置密码验证码在提交前已被消费（并发或重复使用），email={}", email);
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);
        }

        LambdaUpdateWrapper<AccountPO> updateWrapper = new LambdaUpdateWrapper<AccountPO>()
                .set(AccountPO::getPassword, password)
                .set(AccountPO::getSalt, salt)
                .set(AccountPO::getAlgorithm, algorithm)
                .eq(AccountPO::getEmail, email);
        if (pepperVersion > 0) {
            updateWrapper.set(AccountPO::getPepperVersion, pepperVersion);
        } else {
            // 显式置 NULL：无 pepper 的新哈希若保留旧版本号，下次验证会套用 secret 而永远失败
            updateWrapper.setSql("pepper_version = NULL");
        }
        boolean updated = accountService.update(updateWrapper);
        if (!updated) {
            // B3-1 / R-03：邮箱不存在（或验证码校验期间账号被并发删除）时，对外必须与"验证码错误"一致
            // （404003），不能再返回 404001「该邮箱未注册」——否则会重新打开注册状态枚举面。
            // 内部保留日志，便于排查"验证码有效但账号已不存在"的竞态。
            log.warn("重置密码失败：邮箱未注册或账号已被删除，按验证码错误统一返回，email={}", email);
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);
        }
        log.info("重置密码成功：email={}, algorithm={}", email, algorithm);

        String account = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, email));
        if (account == null) {
            log.error("邮箱 [{}] 密码已重置，但账号索引查询失败，无法强制登出/发送通知", email);
            return;
        }

        // 无事务：UPDATE 已自动提交，此处失效缓存不会与"未提交的新密码"竞态
        accountCache.invalidate(account);

        // T10：重置成功即解锁并清零（锁定中重置密码后必须能立即登录，规格 §8.1#11）。
        // 无事务后这里已是第二条独立写：clear 失败不能把"密码已改成功"回滚掉，只记 WARN。
        try {
            throttle.clear(account);
        } catch (RuntimeException e) {
            log.warn("重置密码后清除限流行失败（密码已重置，账号可能仍处于锁定），account={}: {}",
                    account, e.toString());
        }

        try {
            StpUtil.logout(account);
        } catch (Exception e) {
            log.warn("重置密码后登出账号 [{}] 失败: {}", account, e.getMessage());
        }
        
        MailUtil.sendPasswordResetNotifyAsync(email, account);
    }

    /**
     * 红队 A#7：pepper 启用时新密码哈希固定使用 Argon2（三参会真正套用 secret）；
     * 未注册 Argon2 时按现有 {@code ALGORITHM_UNAVAILABLE} 语义失败。
     */
    private PasswordEncryptor selectHasher() {
        if (!pepper.enabled()) return encryptor;
        PasswordEncryptor argon2 = selector.select(ALGORITHM_ARGON2);
        if (argon2 == null) {
            log.error("pepper 已启用但 Argon2 加密器未注册，拒绝写入新密码哈希");
            throw ApiException.of(ErrorCode.ALGORITHM_UNAVAILABLE);
        }
        return argon2;
    }
}
