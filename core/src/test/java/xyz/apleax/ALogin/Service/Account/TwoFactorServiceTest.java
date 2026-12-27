package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xyz.apleax.ALogin.BO.LoginBO;
import xyz.apleax.ALogin.Config.LoginThrottleProperties;
import xyz.apleax.ALogin.Config.TwoFactorKeyProperties;
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.AccountTwoFactorPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.Handoff;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.PO.UserConfigPO;
import xyz.apleax.ALogin.SQL.Service.IAccountTwoFactorService;
import xyz.apleax.ALogin.SQL.Service.ITwoFactorEnrollmentService;
import xyz.apleax.ALogin.SQL.Service.Impl.ILoginThrottleServiceImpl;
import xyz.apleax.ALogin.Service.TwoFactor.AccountLockGuard;
import xyz.apleax.ALogin.Service.TwoFactor.TotpService;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorAttemptGuard;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorChallengeService;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorKeyService;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorService;
import xyz.apleax.ALogin.Service.Bedrock.BedrockServiceImpl;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.User.UserConfigServiceImpl;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.VO.TwoFactorSetupResponseVO;
import xyz.apleax.ALogin.VO.TwoFactorSetupVO;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 双因素验证端到端业务编排（真实 H2/MyBatis + 真实 Sa-Token 上下文）：
 * 绑定确认、换绑、关闭、密码登录两阶段、重放、会话撤销与挑战失效。
 */
class TwoFactorServiceTest {
    private static final String ACCOUNT = "tf000001";
    private static final String EMAIL = "two-factor@test.local";
    private static final String PASSWORD = "Passw0rd!123";
    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private static final String IP = "203.0.113.88";

    @TempDir
    Path tempDir;

    private TestAccountDb db;
    private TestClock clock;
    private TotpService totp;
    private TwoFactorService service;
    private LoginServiceImpl loginService;
    private LoginThrottleService throttle;
    private final AtomicReference<String> sentCode = new AtomicReference<>();
    private Cache<String, IpThrottleState> ipThrottle;
    private LoadingCache<String, AccountPO> accountCache;
    private IAccountTwoFactorService activeRepo;
    private Boolean originalConcurrent;
    private Boolean originalShare;
    private Long originalTimeout;
    private Long originalActiveTimeout;
    private Boolean originalDynamic;

    @BeforeEach
    void setUp() {
        SaTokenConfig cfg = SaManager.getConfig();
        originalConcurrent = cfg.getIsConcurrent();
        originalShare = cfg.getIsShare();
        originalTimeout = cfg.getTimeout();
        originalActiveTimeout = cfg.getActiveTimeout();
        originalDynamic = cfg.getDynamicActiveTimeout();
        cfg.setIsConcurrent(false).setIsShare(false).setTimeout(2_592_000L).setActiveTimeout(172_800L)
                .setDynamicActiveTimeout(true).setAutoRenew(true);
        SaTokenContextMockUtil.setMockContext();
        clock = new TestClock(1_800_000_000_000L);
        sentCode.set(null);
        db = new TestAccountDb();
        insertAccount(ACCOUNT, EMAIL);
        accountCache = Caffeine.newBuilder().maximumSize(32).build(db::selectByAccount);
        LoadingCache<AccountIndexCache, String> indexCache = Caffeine.newBuilder().maximumSize(32).build(index -> {
            if (index.index() != AccountType.EMAIL) return null;
            AccountPO po = db.selectByEmail(index.value());
            return po == null ? null : po.getAccount();
        });
        PasswordEncryptor fakeArgon = new PasswordEncryptor() {
            @Override
            public String encrypt(String password, String salt) {
                return hash(password, salt);
            }

            @Override
            public String algorithmName() {
                return "ARGON2";
            }
        };
        EncryptorSelector selector = new EncryptorSelector(List.of(fakeArgon));
        Argon2Gate gate = new Argon2Gate(2, 5_000);
        PepperService pepper = new PepperService(false, tempDir.resolve("peppers.json"), new PepperService.AccountCounter() {
            @Override
            public long countAll() {
                return 0;
            }

            @Override
            public long countByVersion(int version) {
                return 0;
            }
        });
        pepper.start();
        activeRepo = db.twoFactorService();
        ITwoFactorEnrollmentService pendingRepo = db.enrollmentService();
        totp = TotpService.forTest(clock);
        TwoFactorKeyService keys = TwoFactorKeyService.forTest(tempDir.resolve("two-factor-keys.json"));
        TwoFactorAttemptGuard guard = TwoFactorAttemptGuard.forTest(clock);
        TwoFactorChallengeService challenges = TwoFactorChallengeService.forTest(clock);
        AccountLockGuard accountLock = new AccountLockGuard();
        AccountLoginStateService loginState = new AccountLoginStateService(db.loginStateService());
        LoginSessionCompleter completer = new LoginSessionCompleter(loginState);
        ipThrottle = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(10)).build();
        Cache<String, IpSendQuota> ipQuota = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(24)).build();
        LoadingCache<VerifyCodeKey, VerifyCodePOJO> codes = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(30))
                .build(key -> new VerifyCodePOJO("ABCD", null));
        ILoginThrottleServiceImpl throttleStore = new ILoginThrottleServiceImpl();
        throttleStore.setBaseMapper(db.throttleMapper());
        throttle = new LoginThrottleService(throttleStore, new EnabledThrottleProperties(), accountCache,
                ipThrottle, ipQuota, codes, new VerifyCodeQuotaService(new VerifyCodeRateLimitProperties()));
        throttle.setClock(clock::millis);
        throttle.setVerifyCodeSender((email, code) -> {
            sentCode.set(code);
            return true;
        });
        service = TwoFactorService.forTest(activeRepo, pendingRepo, accountCache, selector, fakeArgon, pepper, gate,
                totp, keys, throttle, new TwoFactorKeyProperties(), guard, challenges, accountLock, completer, clock);
        loginService = new LoginServiceImpl(accountCache, indexCache, fakeArgon, selector, pepper, gate, throttle,
                new PepperUpgradeWriter(db.accountService(null), accountCache), loginState, service, accountLock, completer);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        if (StpUtil.isLogin()) StpUtil.logout();
        SaTokenConfig cfg = SaManager.getConfig();
        cfg.setIsConcurrent(originalConcurrent).setIsShare(originalShare).setTimeout(originalTimeout)
                .setActiveTimeout(originalActiveTimeout).setDynamicActiveTimeout(originalDynamic);
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void setupOnlyEnablesAfterValidConfirmationAndRejectsWrongCurrentPassword() {
        TwoFactorSetupVO wrong = setupRequest("wrong-password", null);
        assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, wrong, IP)).errorCode());
        assertNull(db.selectEnrollment(ACCOUNT));

        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP);
        assertEquals(totp.otpauthUri("ALogin", EMAIL, material.manualKey()), material.otpauthUri());
        assertFalse(material.otpauthUri().startsWith("data:image/"), "后端只返回标准 otpauth URI，不再生成图片");
        assertFalse(service.isEnabled(ACCOUNT), "生成绑定材料但不确认时绝不能生效");
        assertNotNull(db.selectEnrollment(ACCOUNT));
        assertNull(db.selectTwoFactor(ACCOUNT));
        assertEquals(EMAIL, accountCache.get(ACCOUNT).getEmail());

        long step = totp.currentStep();
        String valid = totp.codeAt(material.manualKey(), step);
        String wrongCode = valid.equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.confirm(ACCOUNT, wrongCode)).errorCode());
        assertFalse(service.isEnabled(ACCOUNT), "错误动态码不得半开启");
        assertNotNull(db.selectEnrollment(ACCOUNT), "错误动态码不消耗待确认材料");

        service.confirm(ACCOUNT, valid);
        assertTrue(service.isEnabled(ACCOUNT));
        AccountTwoFactorPO active = db.selectTwoFactor(ACCOUNT);
        assertNotNull(active);
        assertEquals(step, active.getLastUsedStep());
        assertFalse(new String(active.getSecretCiphertext(), java.nio.charset.StandardCharsets.ISO_8859_1)
                .contains(material.manualKey()), "库里只能有密文");
        assertNull(db.selectEnrollment(ACCOUNT));
    }

    @Test
    void passwordLoginReturnsChallengeWithoutTokenThenSecondStepCompletesOriginalDevice() {
        // 先建立并保留一个网页会话，用于完成绑定；随后退出，以干净态验证密码登录。
        SaTokenInfo initial = loginService.login(loginBo(LoginDevice.WEB_PC), null);
        String secret = enableWithCurrentSession();
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(initial.getTokenValue()));
        StpUtil.logout();
        long beforeLogin = db.selectLoginState(ACCOUNT).getLastLoginTime();
        clock.advanceSeconds(30);

        ApiException challenge = assertThrows(ApiException.class,
                () -> loginService.login(loginBo(LoginDevice.WEB_MOBILE), null));
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, challenge.errorCode());
        Map<?, ?> data = (Map<?, ?>) challenge.data();
        String token = (String) data.get("challengeToken");
        assertNotNull(token);
        assertTrue(token.length() >= 40, "挑战是高熵不透明凭证");
        assertTrue(StpUtil.getTokenValueListByLoginId(ACCOUNT).isEmpty(), "密码正确但未过 2FA 不得签发任何 AToken/游戏键");
        assertEquals(beforeLogin, db.selectLoginState(ACCOUNT).getLastLoginTime(), "挑战阶段不得写最后登录时间");

        long step = totp.currentStep();
        String code = totp.codeAt(secret, step);
        SaTokenInfo info = service.verifyLogin(token, code);
        assertEquals("web_mobile", info.getLoginDeviceType(), "必须沿用密码阶段解析出的设备，不按第二步请求重猜");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(info.getTokenValue()));
        assertEquals("email", StpUtil.getTokenSession().get("loginMethod"));
        AccountLoginStatePO state = db.selectLoginState(ACCOUNT);
        assertEquals(IP, state.getLastLoginIp());
        assertNotNull(state.getLastLoginTime());
        assertTrue(state.getLastLoginTime() >= beforeLogin);

        // 同一挑战与同一码均不可重放；再次登录仍必须重新过挑战（同账号同 IP 同设备快捷分支被禁用）。
        clock.advanceSeconds(30);
        assertThrows(ApiException.class, () -> service.verifyLogin(token, totp.codeAt(secret, totp.currentStep())));
        ApiException again = assertThrows(ApiException.class,
                () -> loginService.login(loginBo(LoginDevice.WEB_MOBILE), null));
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, again.errorCode());
        String token2 = (String) ((Map<?, ?>) again.data()).get("challengeToken");
        long step2 = totp.currentStep();
        String reusedCode = totp.codeAt(secret, step2 - 1);
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.verifyLogin(token2, reusedCode)).errorCode(), "已用于上一步登录的码不能重放");
        assertTrue(service.isLoginChallengeActive(token2), "单个错误码不应烧毁整个挑战");
        SaTokenInfo info2 = service.verifyLogin(token2, totp.codeAt(secret, step2));
        assertEquals("web_mobile", info2.getLoginDeviceType());
    }

    @Test
    void gameDeviceAndTempTokenContextSurviveChallenge() {
        String secret = enableWithCurrentSession();
        StpUtil.logout();
        clock.advanceSeconds(30);
        LoginBO bo = loginBo(LoginDevice.GAME);
        ApiException challenge = assertThrows(ApiException.class, () -> loginService.login(bo, UUID.randomUUID().toString()));
        Map<?, ?> data = (Map<?, ?>) challenge.data();
        SaTokenInfo info = service.verifyLogin((String) data.get("challengeToken"),
                totp.codeAt(secret, totp.currentStep()));
        assertEquals("game", info.getLoginDeviceType());
        assertTrue(info.getTokenTimeout() <= 86_400L + 30L, "游戏键仍走原 24 小时 TTL 策略");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(info.getTokenValue()));
    }

    @Test
    void bedrockXuidAutoLoginStillBypassesPasswordSecondFactorByProductDecision() {
        enableWithCurrentSession();
        assertTrue(service.isEnabled(ACCOUNT));
        String xuid = "2535412345678901";
        LoadingCache<AccountIndexCache, String> bedrockIndex = Caffeine.newBuilder().build(index ->
                index.index() == AccountType.BEDROCK_XUID && xuid.equals(index.value()) ? ACCOUNT : null);
        LoadingCache<String, UserConfigPO> configCache = Caffeine.newBuilder().build(UserConfigPO::defaults);
        UserConfigServiceImpl userConfig = new UserConfigServiceImpl(null, configCache, service);
        PremiumAssertionService assertion = new PremiumAssertionService() {
            @Override
            public boolean matchesSharedKey(String key) {
                return "test-key".equals(key);
            }
        };
        Cache<String, Handoff> handoffs = Caffeine.newBuilder().build();
        BedrockServiceImpl bedrock = new BedrockServiceImpl(assertion, db.accountService(null), accountCache,
                bedrockIndex, userConfig, handoffs, new AccountLoginStateService(db.loginStateService()));

        String token = bedrock.autoLogin("test-key", xuid, null);
        assertNotNull(token);
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(token), "按产品口径，2FA 开启期间基岩 XUID 免密仍直接签发 game 会话");
        assertTrue(service.isEnabled(ACCOUNT), "免密登录不得改动已开启的 2FA 状态");
    }

    @Test
    void successfulConfirmationRevokesOtherSessionsButKeepsCurrent() {
        SaTokenInfo pc = loginService.login(loginBo(LoginDevice.WEB_PC), null);
        SaTokenInfo mobile = loginService.login(loginBo(LoginDevice.WEB_MOBILE), null);
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(pc.getTokenValue()));
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(mobile.getTokenValue()));
        assertEquals(mobile.getTokenValue(), StpUtil.getTokenValue(), "当前上下文应为最近登录的移动端会话");

        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP);
        service.confirm(ACCOUNT, totp.codeAt(material.manualKey(), totp.currentStep()));
        assertNull(StpUtil.getLoginIdByToken(pc.getTokenValue()), "开启 2FA 后其他已登录会话必须失效");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(mobile.getTokenValue()), "当前会话保留");
    }

    @Test
    void rebindNeedsCurrentCodeKeepsOldUntilConfirmThenInvalidatesOldSecret() {
        String oldSecret = enableWithCurrentSession();
        String oldCredentialId = db.selectTwoFactor(ACCOUNT).getCredentialId();
        clock.advanceSeconds(30);
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP)).errorCode());
        TwoFactorSetupResponseVO next = service.beginSetup(ACCOUNT, setupRequest(PASSWORD,
                totp.codeAt(oldSecret, totp.currentStep())), IP);
        assertNotEquals(oldSecret, next.manualKey());
        assertThrows(ApiException.class,
                () -> service.confirm(ACCOUNT, totp.codeAt(oldSecret, totp.currentStep())));
        assertTrue(service.isEnabled(ACCOUNT));

        clock.advanceSeconds(30);
        service.confirm(ACCOUNT, totp.codeAt(next.manualKey(), totp.currentStep()));
        AccountTwoFactorPO active = db.selectTwoFactor(ACCOUNT);
        assertNotEquals(oldCredentialId, active.getCredentialId(), "换绑必须生成新的凭据代次");

        StpUtil.logout();
        clock.advanceSeconds(30);
        ApiException challenge = assertThrows(ApiException.class, () -> loginService.login(loginBo(LoginDevice.WEB_PC), null));
        String token = (String) ((Map<?, ?>) challenge.data()).get("challengeToken");
        String oldCandidate = totp.codeAt(oldSecret, totp.currentStep());
        String newCandidate = totp.codeAt(next.manualKey(), totp.currentStep());
        if (oldCandidate.equals(newCandidate)) {
            clock.advanceSeconds(30);
            oldCandidate = totp.codeAt(oldSecret, totp.currentStep());
            newCandidate = totp.codeAt(next.manualKey(), totp.currentStep());
        }
        String oldCode = oldCandidate;
        String newCode = newCandidate;
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.verifyLogin(token, oldCode)).errorCode(),
                "换绑确认后旧密钥立即失效");
        SaTokenInfo info = service.verifyLogin(token, newCode);
        assertEquals("web_pc", info.getLoginDeviceType(), "新验证器可以完成登录");
    }

    @Test
    void disableRequiresCurrentCodeAndThenPasswordLoginNeedsNoSecondStep() {
        String secret = enableWithCurrentSession();
        clock.advanceSeconds(30);
        String current = totp.codeAt(secret, totp.currentStep());
        String wrong = current.equals("000000") ? "000001" : "000000";
        assertThrows(ApiException.class, () -> service.disable(ACCOUNT, wrong));
        assertTrue(service.isEnabled(ACCOUNT), "错误码不能关闭 2FA");

        service.disable(ACCOUNT, current);
        assertFalse(service.isEnabled(ACCOUNT));
        assertNull(db.selectTwoFactor(ACCOUNT));
        StpUtil.logout();
        SaTokenInfo info = loginService.login(loginBo(LoginDevice.WEB_PC), null);
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(info.getTokenValue()), "关闭后签名密码登录恢复原行为");
    }

    @Test
    void changingPasswordOrDisablingInvalidatesOutstandingLoginChallenge() {
        String secret = enableWithCurrentSession();
        StpUtil.logout();
        clock.advanceSeconds(30);
        ApiException first = assertThrows(ApiException.class, () -> loginService.login(loginBo(LoginDevice.WEB_PC), null));
        String tokenA = (String) ((Map<?, ?>) first.data()).get("challengeToken");
        db.exec("UPDATE account SET password = 'changed-outside-login' WHERE account = '" + ACCOUNT + "'");
        accountCache.invalidate(ACCOUNT);
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.verifyLogin(tokenA, totp.codeAt(secret, totp.currentStep()))).errorCode());
        assertFalse(service.isLoginChallengeActive(tokenA), "口令版本变化后旧挑战应被清理");

        // 恢复原口令哈希以重新建立一个挑战，再关闭 2FA，验证关闭也会作废挑战。
        db.exec("UPDATE account SET password = '" + hash(PASSWORD, SALT) + "' WHERE account = '" + ACCOUNT + "'");
        accountCache.invalidate(ACCOUNT);
        clock.advanceSeconds(30);
        ApiException second = assertThrows(ApiException.class, () -> loginService.login(loginBo(LoginDevice.WEB_PC), null));
        String tokenB = (String) ((Map<?, ?>) second.data()).get("challengeToken");
        service.disable(ACCOUNT, totp.codeAt(secret, totp.currentStep()));
        assertFalse(service.isLoginChallengeActive(tokenB));
        assertThrows(ApiException.class, () -> service.verifyLogin(tokenB, totp.codeAt(secret, totp.currentStep())));
    }

    @Test
    void setupPasswordFailuresShareLoginThrottleChallengeLockAndReset() {
        for (int i = 0; i < 2; i++) {
            ApiException wrong = assertThrows(ApiException.class,
                    () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password", null), IP));
            assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, wrong.errorCode());
            assertNull(db.selectEnrollment(ACCOUNT), "密码错误不得生成待确认材料");
        }
        assertNotNull(db.selectThrottle(ACCOUNT));
        assertEquals(2, db.selectThrottle(ACCOUNT).getFailCount());
        assertEquals(IP, db.selectThrottle(ACCOUNT).getLastFailIp(), "Setup 的失败必须计入同一账号/IP限流");

        ApiException third = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password", null), IP));
        assertEquals(ErrorCode.LOGIN_CHALLENGE_REQUIRED, third.errorCode());
        Map<?, ?> challengeData = (Map<?, ?>) third.data();
        assertEquals("t***@test.local", challengeData.get("email"));
        assertEquals(true, challengeData.get("codeSent"));
        assertEquals(60L, challengeData.get("retryAfterSeconds"));
        String emailCode = sentCode.get();
        assertNotNull(emailCode);

        ApiException noCode = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP));
        assertEquals(ErrorCode.LOGIN_CHALLENGE_REQUIRED, noCode.errorCode());
        assertEquals(false, ((Map<?, ?>) noCode.data()).get("codeSent"));
        assertNull(db.selectEnrollment(ACCOUNT), "限流挑战态不得生成绑定材料");

        TwoFactorSetupVO withCode = setupRequest("wrong-password", null);
        withCode.setVerifyCode(emailCode);
        ApiException wrongAfterCode = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, withCode, IP));
        assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, wrongAfterCode.errorCode());

        ApiException lockedFailure = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password", null), IP));
        assertEquals(ErrorCode.LOGIN_LOCKED, lockedFailure.errorCode());
        ApiException lockedCorrect = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP));
        assertEquals(ErrorCode.LOGIN_LOCKED, lockedCorrect.errorCode(), "锁定期间正确密码也须等待");
        assertNull(db.selectEnrollment(ACCOUNT));

        clock.advanceSeconds(601);
        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP);
        assertTrue(material.otpauthUri().startsWith("otpauth://totp/"));
        assertNull(db.selectThrottle(ACCOUNT), "正确密码成功清除账号限流行");
    }

    @Test
    void setupHonorsExistingIpCooldownAndRejectsUnavailableClientIp() {
        ipThrottle.put(IP, new IpThrottleState(clock.millis(), 10, clock.millis() + 120_000L));
        ApiException cooling = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP));
        assertEquals(ErrorCode.LOGIN_IP_THROTTLED, cooling.errorCode());
        assertEquals(120L, ((Map<?, ?>) cooling.data()).get("retryAfterSeconds"));
        assertEquals(ErrorCode.IP_UNAVAILABLE, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), null)).errorCode());
        assertNull(db.selectEnrollment(ACCOUNT), "限流或非法IP拒绝不得生成绑定材料");
    }

    private String enableWithCurrentSession() {
        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD, null), IP);
        service.confirm(ACCOUNT, totp.codeAt(material.manualKey(), totp.currentStep()));
        return material.manualKey();
    }

    private TwoFactorSetupVO setupRequest(String password, String currentCode) {
        TwoFactorSetupVO vo = new TwoFactorSetupVO();
        vo.setPassword(password);
        vo.setCurrentCode(currentCode);
        return vo;
    }

    private LoginBO loginBo(LoginDevice device) {
        LoginBO bo = new LoginBO();
        bo.setAccount_type(AccountType.EMAIL);
        bo.setEmail(EMAIL);
        bo.setPassword(PASSWORD);
        bo.setReal_ip(IP);
        bo.setDevice(device);
        return bo;
    }

    private static String hash(String password, String salt) {
        return "testhash:" + password + ":" + salt;
    }

    private void insertAccount(String account, String email) {
        AccountPO po = new AccountPO();
        po.setAccount(account);
        po.setEmail(email);
        po.setNickName("n" + account);
        po.setPassword(hash(PASSWORD, SALT));
        po.setSalt(SALT);
        po.setAlgorithm("ARGON2");
        po.setRegistrationTime(clock.millis() / 1000);
        po.setMcUuid(UUID.randomUUID());
        assertEquals(1, db.mapper().insert(po));
    }

    private static final class EnabledThrottleProperties extends LoginThrottleProperties {
        @Override
        public boolean enabled() {
            return true;
        }
    }

    private static final class TestClock extends Clock {
        private long millis;

        TestClock(long millis) {
            this.millis = millis;
        }

        void advanceSeconds(long seconds) {
            millis += seconds * 1000L;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

}
