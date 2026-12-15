package xyz.apleax.ALogin.Service.Account;

import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.Util.VerifyCodeUtil;

/**
 * 验证码服务
 *
 * @author Apleax
 * @see VerifyCodeServiceImpl#verifyCode(VerifyCodeKey)
 */
@Slf4j
@Managed
@DamiTopic("account")
public class VerifyCodeServiceImpl {
    private final LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    /**
     * 验证码邮件提交入口；生产走 {@link VerifyCodeUtil#sendAsync}，单测可替换以断言"未注册邮箱不发送"
     */
    private VerifyCodeSender verifyCodeSender = VerifyCodeUtil::sendAsync;

    public VerifyCodeServiceImpl(
            @Inject("VerifyCode") LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache) {
        this.verifyCodeCache = verifyCodeCache;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
    }

    /**
     * 单测注入邮件提交入口（同包可见）
     */
    void setVerifyCodeSender(VerifyCodeSender sender) {
        this.verifyCodeSender = sender == null ? VerifyCodeUtil::sendAsync : sender;
    }

    /**
     * 发送验证码。
     * <p>
     * <b>B3-1 / R-03</b>：重置密码场景对未注册邮箱必须与已注册邮箱返回<b>相同</b>的结果——
     * 不再抛 {@code 404001 该邮箱未注册}，也不发送邮件；但仍然走同一个验证码缓存分支与 60s 冷却判定，
     * 使"正常返回 / 60s 内重复请求 429001"两个可观测行为与已注册邮箱一致，避免把响应差异当枚举面。
     * 已注册路径的生成/发送逻辑保持不变。
     *
     * @param verifyCodeKey 验证码信息
     * @see VerifyCodeKey
     */
    public void verifyCode(VerifyCodeKey verifyCodeKey) {
        if (verifyCodeKey == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        boolean resetUnknownEmail = verifyCodeKey.type() == VerifyCodeType.RESET_PASSWORD
                && !isRegisteredEmail(verifyCodeKey.email());
        VerifyCodePOJO verifyCodePOJO = verifyCodeCache.get(verifyCodeKey);
        synchronized (verifyCodePOJO) {
            if (verifyCodePOJO.getTime() != null) {
                long remainderTime = (System.currentTimeMillis() / 1000 - verifyCodePOJO.getTime());
                if (remainderTime < 60) throw ApiException.withData(ErrorCode.VERIFY_CODE_FREQUENT, 60 - remainderTime);
            }
            if (resetUnknownEmail) {
                // 未注册邮箱：不生成/不发送邮件，只写冷却时间并正常返回（对外与已注册完全一致）
                log.debug("重置密码验证码请求：邮箱未注册，按统一成功处理且不发信，email={}",
                        maskEmail(verifyCodeKey.email()));
                verifyCodePOJO.setTime(System.currentTimeMillis() / 1000);
                return;
            }
            boolean sent = verifyCodeSender.send(verifyCodeKey.email(), verifyCodePOJO.getVerifyCode());
            if (!sent) {
                log.warn("验证码邮件提交失败，email={}, type={}", maskEmail(verifyCodeKey.email()), verifyCodeKey.type());
                throw ApiException.of(ErrorCode.MAIL_SEND_FAILED);
            }
            verifyCodePOJO.setTime(System.currentTimeMillis() / 1000);
        }
    }

    /**
     * 邮箱是否已注册（先索引再读账号缓存，与已注册路径的查询步骤保持一致，避免额外的时序差）
     */
    private boolean isRegisteredEmail(String email) {
        if (email == null || email.isBlank()) return false;
        String accountId = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, email));
        if (accountId == null) return false;
        return accountCache.get(accountId) != null;
    }

    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) return email;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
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
}
