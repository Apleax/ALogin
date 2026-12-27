package xyz.apleax.ALogin.Service.Account;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B3-1：重置密码验证码不再枚举注册邮箱（纯缓存 + 可替换邮件提交入口，不启动容器/不连 SMTP）。
 * <p>
 * 覆盖：未注册邮箱正常返回且不发信、已注册路径保持只发一封、60s 冷却语义在两条路径一致、
 * 注册验证码不受影响、发送失败不写冷却可立即重试。
 *
 * @author Apleax
 */
class VerifyCodeServiceImplTest {
    private static final String REGISTERED_EMAIL = "known@test.local";
    private static final String REGISTERED_ACCOUNT = "10000001";

    private final AtomicInteger mailCount = new AtomicInteger();
    private final List<String> sentEmails = new CopyOnWriteArrayList<>();
    private LoadingCache<VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;
    private VerifyCodeServiceImpl service;

    @BeforeEach
    void setUp() {
        verifyCodeCache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(30))
                .build(key -> new VerifyCodePOJO(RandomStringUtils.generateLowerUpper(4), null));
        LoadingCache<String, AccountPO> accountCache = Caffeine.newBuilder().maximumSize(16)
                .build(account -> {
                    if (!REGISTERED_ACCOUNT.equals(account)) return null;
                    AccountPO po = new AccountPO();
                    po.setAccount(account);
                    po.setEmail(REGISTERED_EMAIL);
                    return po;
                });
        LoadingCache<AccountIndexCache, String> accountIndexCache = Caffeine.newBuilder().maximumSize(16)
                .build(index -> index.index() == AccountType.EMAIL && REGISTERED_EMAIL.equals(index.value())
                        ? REGISTERED_ACCOUNT : null);
        service = new VerifyCodeServiceImpl(verifyCodeCache, accountCache, accountIndexCache);
        service.setVerifyCodeSender((email, code) -> {
            mailCount.incrementAndGet();
            sentEmails.add(email);
            return true;
        });
    }

    private static VerifyCodeKey key(String email, VerifyCodeType type) {
        return new VerifyCodeKey(email, type);
    }

    @Test
    void unknownResetEmailReturnsNormallyWithoutSending() {
        String email = "ghost@test.local";
        VerifyCodeKey key = key(email, VerifyCodeType.RESET_PASSWORD);

        service.verifyCode(key);

        assertEquals(0, mailCount.get(), "未注册邮箱不得发送重置验证码");
        VerifyCodePOJO pojo = verifyCodeCache.getIfPresent(key);
        assertNotNull(pojo, "未注册邮箱也要走同一个验证码缓存分支");
        assertNotNull(pojo.getTime(), "未注册邮箱同样写 60s 冷却，行为与已注册一致");
        ApiException frequent = assertThrows(ApiException.class, () -> service.verifyCode(key));
        assertEquals(ErrorCode.VERIFY_CODE_FREQUENT, frequent.errorCode(), "60s 内重复请求同样 429001");
        long retryAfterSeconds = ((Number) frequent.data()).longValue();
        assertTrue(retryAfterSeconds > 0 && retryAfterSeconds <= 60, "剩余秒应在 (0,60]：" + retryAfterSeconds);
        assertEquals(0, mailCount.get());
    }

    @Test
    void registeredResetEmailSendsExactlyOneMail() {
        String email = REGISTERED_EMAIL;
        VerifyCodeKey key = key(email, VerifyCodeType.RESET_PASSWORD);

        service.verifyCode(key);

        assertEquals(1, mailCount.get(), "已注册邮箱必须发一封");
        assertEquals(email, sentEmails.get(0));
        ApiException frequent = assertThrows(ApiException.class, () -> service.verifyCode(key));
        assertEquals(ErrorCode.VERIFY_CODE_FREQUENT, frequent.errorCode());
        assertEquals(1, mailCount.get(), "60s 冷却内不得再发");
    }

    @Test
    void registerTypeStillSendsForUnregisteredEmail() {
        service.verifyCode(key("new-user@test.local", VerifyCodeType.REGISTER));

        assertEquals(1, mailCount.get(), "注册验证码的发信逻辑不受 B3-1 影响");
        assertEquals("new-user@test.local", sentEmails.get(0));
    }

    @Test
    void sendFailureDoesNotWriteCooldownAndAllowsImmediateRetry() {
        service.setVerifyCodeSender((email, code) -> false);
        VerifyCodeKey key = key("retry@test.local", VerifyCodeType.REGISTER);

        ApiException error = assertThrows(ApiException.class, () -> service.verifyCode(key));
        assertEquals(ErrorCode.MAIL_SEND_FAILED, error.errorCode());
        assertNull(verifyCodeCache.getIfPresent(key).getTime(), "发送失败不得写冷却（允许立即重试）");

        service.setVerifyCodeSender((email, code) -> {
            mailCount.incrementAndGet();
            return true;
        });
        service.verifyCode(key);
        assertEquals(1, mailCount.get());
        assertNotNull(verifyCodeCache.getIfPresent(key).getTime());
    }

    @Test
    void unknownAndRegisteredResetEmailsExposeSameObservableBehaviour() {
        VerifyCodeKey unknown = key("ghost2@test.local", VerifyCodeType.RESET_PASSWORD);
        VerifyCodeKey registered = key(REGISTERED_EMAIL, VerifyCodeType.RESET_PASSWORD);

        // 首次请求：两者都不抛异常（HTTP 200），只有已注册那封真正发出
        service.verifyCode(unknown);
        service.verifyCode(registered);
        assertEquals(1, mailCount.get(), "只有已注册邮箱发信");
        assertNotNull(verifyCodeCache.getIfPresent(unknown).getTime());
        assertNotNull(verifyCodeCache.getIfPresent(registered).getTime());

        // 60s 内重复：两者都是 429001，且剩余秒都在 (0,60]
        ApiException unknownAgain = assertThrows(ApiException.class, () -> service.verifyCode(unknown));
        ApiException registeredAgain = assertThrows(ApiException.class, () -> service.verifyCode(registered));
        assertEquals(ErrorCode.VERIFY_CODE_FREQUENT, unknownAgain.errorCode());
        assertEquals(unknownAgain.errorCode(), registeredAgain.errorCode());
        long unknownRemaining = ((Number) unknownAgain.data()).longValue();
        long registeredRemaining = ((Number) registeredAgain.data()).longValue();
        assertTrue(unknownRemaining > 0 && unknownRemaining <= 60);
        assertTrue(registeredRemaining > 0 && registeredRemaining <= 60);
        assertTrue(Math.abs(unknownRemaining - registeredRemaining) <= 1,
                "两条路径的冷却剩余秒必须来自同一时间基准：" + unknownRemaining + " vs " + registeredRemaining);
        assertEquals(1, mailCount.get(), "重复请求都不得再发信");
    }
}
