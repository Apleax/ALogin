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
import org.noear.solon.data.annotation.Transaction;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.MailUtil;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import static xyz.apleax.ALogin.Util.VerifyCodeUtil.checkVerifyCode;

/**
 * 重置密码服务
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("account")
public class ResetPasswordServiceImpl {
    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final PasswordEncryptor encryptor;
    private final PepperService pepper;
    private final Argon2Gate argon2Gate;
    private final LoginThrottleService throttle;

    public ResetPasswordServiceImpl(
            @Ds("DataBase") IAccountService accountService,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
            @Inject("Algorithm") PasswordEncryptor encryptor,
            PepperService pepper,
            Argon2Gate argon2Gate,
            LoginThrottleService throttle) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.encryptor = encryptor;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
        this.throttle = throttle;
    }

    /**
     * 重置密码：验证码通过后更新密码/盐/算法，强制登出所有会话，并发送通知邮件。
     *
     * @param email        邮箱
     * @param verify_code  验证码
     * @param new_password 新密码
     */
    @Transaction
    public void resetPassword(String email, String verify_code, String new_password) {
        if (email == null || email.isBlank()) throw ApiException.of(ErrorCode.EMAIL_EMPTY);
        if (new_password == null || new_password.isEmpty()) throw ApiException.of(ErrorCode.NEW_PASSWORD_EMPTY);

        if (checkVerifyCode(new VerifyCodeKey(email, VerifyCodeType.RESET_PASSWORD), verify_code))
            throw ApiException.of(ErrorCode.VERIFY_CODE_INVALID);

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
                ? argon2Gate.call(() -> encryptor.encrypt(new_password, salt))
                : argon2Gate.call(() -> encryptor.encrypt(new_password, salt, hashSecret));
        String algorithm = encryptor.algorithmName();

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
            log.warn("重置密码失败：邮箱未注册，email={}", email);
            throw ApiException.of(ErrorCode.EMAIL_NOT_REGISTERED);
        }
        log.info("重置密码成功：email={}, algorithm={}", email, algorithm);

        String account = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, email));
        if (account == null) {
            log.error("邮箱 [{}] 密码已重置，但账号索引查询失败，无法强制登出/发送通知", email);
            return;
        }

        accountCache.invalidate(account);

        // T10：重置成功即解锁并清零（锁定中重置密码后必须能立即登录，规格 §8.1#11）
        throttle.clear(account);

        try {
            StpUtil.logout(account);
        } catch (Exception e) {
            log.warn("重置密码后登出账号 [{}] 失败: {}", account, e.getMessage());
        }
        
        MailUtil.sendPasswordResetNotifyAsync(email, account);
    }
}
