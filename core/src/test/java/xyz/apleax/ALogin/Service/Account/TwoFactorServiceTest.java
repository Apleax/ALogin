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
import xyz.apleax.ALogin.Enum.TwoFactorStatus;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.AccountTwoFactorPO;
import xyz.apleax.ALogin.PO.TwoFactorEnrollmentPO;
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
import xyz.apleax.ALogin.VO.UserConfigVO;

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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 双因素验证端到端业务编排（真实 H2/MyBatis + 真实 Sa-Token 上下文）：
 * 首次绑定、暂停/恢复、解绑、密码登录两阶段、重放、会话撤销与挑战失效。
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
        TwoFactorSetupVO wrong = setupRequest("wrong-password");
        assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, wrong, IP)).errorCode());
        assertNull(db.selectEnrollment(ACCOUNT));

        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP);
        assertEquals(totp.otpauthUri("ALogin", EMAIL, material.manualKey()), material.otpauthUri());
        assertFalse(material.otpauthUri().startsWith("data:image/"), "后端只返回标准 otpauth URI，不再生成图片");
        assertFalse(service.isEnabled(ACCOUNT), "生成绑定材料但不确认时绝不能生效");
        assertEquals(TwoFactorStatus.DISABLED, service.status(ACCOUNT));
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
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));
        assertTrue(service.isEnabled(ACCOUNT));
        assertEquals(Boolean.TRUE, active.getEnabled());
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
    void trustedGeyserPasswordLoginBypassesTotpWithoutDisablingItAndOtherPathsStayProtected() {
        enableWithCurrentSession();
        StpUtil.logout();
        clock.advanceSeconds(30);

        LoginBO geyserForm = loginBo(LoginDevice.GAME);
        geyserForm.setInternalProxy(true);
        SaTokenInfo info = loginService.login(geyserForm, null);
        assertEquals("game", info.getLoginDeviceType());
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(info.getTokenValue()));
        assertTrue(service.isEnabled(ACCOUNT), "Geyser 豁免不得把账号状态改成暂停/解绑");
        assertTrue(StpUtil.getTokenValueListByLoginId(ACCOUNT).contains(info.getTokenValue()));

        StpUtil.logout();
        ApiException web = assertThrows(ApiException.class,
                () -> loginService.login(loginBo(LoginDevice.WEB_PC), null));
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, web.errorCode(), "普通网页密码登录仍必须 TOTP");

        StpUtil.logout();
        ApiException javaGame = assertThrows(ApiException.class,
                () -> loginService.login(loginBo(LoginDevice.GAME), null));
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, javaGame.errorCode(), "普通游戏密码登录仍必须 TOTP");

        StpUtil.logout();
        LoginBO wronglyMarkedWeb = loginBo(LoginDevice.WEB_PC);
        wronglyMarkedWeb.setInternalProxy(true);
        ApiException wrongDevice = assertThrows(ApiException.class,
                () -> loginService.login(wronglyMarkedWeb, null));
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, wrongDevice.errorCode(), "豁免必须同时满足受信任内部标记+game设备");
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

        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP);
        service.confirm(ACCOUNT, totp.codeAt(material.manualKey(), totp.currentStep()));
        assertNull(StpUtil.getLoginIdByToken(pc.getTokenValue()), "开启 2FA 后其他已登录会话必须失效");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(mobile.getTokenValue()), "当前会话保留");
    }

    @Test
    void boundAccountCannotStartSecondBindingWhileEnabledOrPaused() {
        String secret = enableWithCurrentSession();
        String credentialId = db.selectTwoFactor(ACCOUNT).getCredentialId();
        clock.advanceSeconds(30);

        assertEquals(ErrorCode.TWO_FACTOR_ALREADY_BOUND, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP)).errorCode());
        assertNull(db.selectEnrollment(ACCOUNT), "已绑定账号不得生成覆盖用的待确认材料");
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));
        assertEquals(credentialId, db.selectTwoFactor(ACCOUNT).getCredentialId());

        service.toggle(ACCOUNT, false, totp.codeAt(secret, totp.currentStep()));
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        assertEquals(ErrorCode.TWO_FACTOR_ALREADY_BOUND, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP)).errorCode(),
                "暂停仍视为已绑定，不提供换绑");
        assertNull(db.selectEnrollment(ACCOUNT));
        assertEquals(credentialId, db.selectTwoFactor(ACCOUNT).getCredentialId());
        assertFalse(db.selectTwoFactor(ACCOUNT).getEnabled());
    }

    @Test
    void toggleKeepsCredentialPausesWithoutChallengeAndResumeNeedsFreshTotp() {
        String secret = enableWithCurrentSession();
        AccountTwoFactorPO before = db.selectTwoFactor(ACCOUNT);
        String credentialId = before.getCredentialId();
        byte[] sealedSecret = before.getSecretCiphertext().clone();
        clock.advanceSeconds(30);
        String current = totp.codeAt(secret, totp.currentStep());
        String wrong = current.equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, false, wrong)).errorCode());
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT), "错误码不能暂停 2FA");
        assertTrue(db.selectTwoFactor(ACCOUNT).getEnabled());

        service.toggle(ACCOUNT, false, current);
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        assertFalse(service.isEnabled(ACCOUNT));
        AccountTwoFactorPO paused = db.selectTwoFactor(ACCOUNT);
        assertNotNull(paused, "暂停必须保留原绑定行");
        assertEquals(credentialId, paused.getCredentialId());
        assertArrayEquals(sealedSecret, paused.getSecretCiphertext(), "暂停不得重写或丢失密钥密文");
        assertFalse(paused.getEnabled());
        UserConfigVO pausedConfig = userConfig().getConfig(ACCOUNT);
        assertFalse(pausedConfig.twoFactorEnabled());
        assertEquals(TwoFactorStatus.PAUSED, pausedConfig.twoFactorStatus());

        StpUtil.logout();
        SaTokenInfo pausedLogin = loginService.login(loginBo(LoginDevice.WEB_PC), null);
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(pausedLogin.getTokenValue()),
                "暂停期间密码登录不再要求 TOTP 第二步");

        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, true, current)).errorCode(), "暂停刚消费的码不得重放恢复");
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        clock.advanceSeconds(30);
        String wrongNext = totp.codeAt(secret, totp.currentStep()).equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, true, wrongNext)).errorCode());
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));

        String next = totp.codeAt(secret, totp.currentStep());
        service.toggle(ACCOUNT, true, next);
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));
        assertTrue(service.isEnabled(ACCOUNT));
        AccountTwoFactorPO resumed = db.selectTwoFactor(ACCOUNT);
        assertNotNull(resumed);
        assertTrue(resumed.getEnabled());
        assertEquals(credentialId, resumed.getCredentialId(), "恢复复用原绑定凭据");
        assertArrayEquals(sealedSecret, resumed.getSecretCiphertext(), "恢复不生成也不改写密钥");
        assertEquals(totp.currentStep(), resumed.getLastUsedStep());
        UserConfigVO resumedConfig = userConfig().getConfig(ACCOUNT);
        assertTrue(resumedConfig.twoFactorEnabled());
        assertEquals(TwoFactorStatus.ENABLED, resumedConfig.twoFactorStatus());

        StpUtil.logout();
        clock.advanceSeconds(30);
        assertEquals(ErrorCode.TWO_FACTOR_REQUIRED, assertThrows(ApiException.class,
                () -> loginService.login(loginBo(LoginDevice.WEB_PC), null)).errorCode(),
                "恢复后密码登录重新必须走 TOTP 第二步");
    }

    @Test
    void toggleRejectsUnboundMissingFlagAndNoopWithoutConsumingCode() {
        assertEquals(TwoFactorStatus.DISABLED, service.status(ACCOUNT));
        assertFalse(userConfig().getConfig(ACCOUNT).twoFactorEnabled());
        assertEquals(ErrorCode.TWO_FACTOR_NOT_BOUND, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, false, "000000")).errorCode());
        assertEquals(ErrorCode.TWO_FACTOR_NOT_BOUND, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, true, "000000")).errorCode());
        assertEquals(ErrorCode.TWO_FACTOR_NOT_BOUND, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, "000000")).errorCode());

        String secret = enableWithCurrentSession();
        String credentialId = db.selectTwoFactor(ACCOUNT).getCredentialId();
        clock.advanceSeconds(30);
        String current = totp.codeAt(secret, totp.currentStep());
        assertEquals(ErrorCode.PARAM_MISSING, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, null, current)).errorCode());
        assertEquals(ErrorCode.TWO_FACTOR_STATE_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, true, current)).errorCode(), "已启用不能再次启用");
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));
        service.toggle(ACCOUNT, false, current);
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT), "无效状态切换不得消费动态码");
        assertEquals(ErrorCode.TWO_FACTOR_STATE_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, false, "000000")).errorCode(), "已暂停不能再次暂停");
        assertEquals(credentialId, db.selectTwoFactor(ACCOUNT).getCredentialId());
    }

    @Test
    void unbindRequiresTotpAndReturnsToUnboundAllowingFreshBinding() {
        String firstSecret = enableWithCurrentSession();
        String firstCredentialId = db.selectTwoFactor(ACCOUNT).getCredentialId();
        clock.advanceSeconds(30);
        String current = totp.codeAt(firstSecret, totp.currentStep());
        String wrong = current.equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, wrong)).errorCode());
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT), "错误码不能解绑");
        assertNotNull(db.selectTwoFactor(ACCOUNT));

        service.unbind(ACCOUNT, current);
        assertEquals(TwoFactorStatus.DISABLED, service.status(ACCOUNT));
        assertFalse(service.isEnabled(ACCOUNT));
        assertNull(db.selectTwoFactor(ACCOUNT), "解绑才真正删除凭据行");
        assertNull(db.selectEnrollment(ACCOUNT));
        assertEquals(ErrorCode.TWO_FACTOR_NOT_BOUND, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, current)).errorCode());
        UserConfigVO unboundConfig = userConfig().getConfig(ACCOUNT);
        assertFalse(unboundConfig.twoFactorEnabled());
        assertEquals(TwoFactorStatus.DISABLED, unboundConfig.twoFactorStatus());

        StpUtil.logout();
        SaTokenInfo plain = loginService.login(loginBo(LoginDevice.WEB_PC), null);
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(plain.getTokenValue()), "解绑后密码登录不再要求 TOTP");
        StpUtil.logout();

        TwoFactorSetupResponseVO second = service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP);
        assertFalse(firstSecret.equals(second.manualKey()), "解绑后重新绑定生成新密钥");
        service.confirm(ACCOUNT, totp.codeAt(second.manualKey(), totp.currentStep()));
        AccountTwoFactorPO rebound = db.selectTwoFactor(ACCOUNT);
        assertNotNull(rebound);
        assertTrue(rebound.getEnabled());
        assertFalse(firstCredentialId.equals(rebound.getCredentialId()), "重新绑定是新凭据代次");

        clock.advanceSeconds(30);
        String pauseCode = totp.codeAt(second.manualKey(), totp.currentStep());
        service.toggle(ACCOUNT, false, pauseCode);
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, pauseCode)).errorCode(), "暂停状态解绑同样必须验证当前 TOTP 且防重放");
        assertNotNull(db.selectTwoFactor(ACCOUNT));
        clock.advanceSeconds(30);
        String wrongNext = totp.codeAt(second.manualKey(), totp.currentStep()).equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, wrongNext)).errorCode());
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        service.unbind(ACCOUNT, totp.codeAt(second.manualKey(), totp.currentStep()));
        assertEquals(TwoFactorStatus.DISABLED, service.status(ACCOUNT));
        assertNull(db.selectTwoFactor(ACCOUNT));
    }

    @Test
    void changingPasswordOrPausingInvalidatesOutstandingLoginChallenge() {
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

        // 恢复原口令哈希以重新建立一个挑战，再暂停 2FA，验证暂停也会作废挑战。
        db.exec("UPDATE account SET password = '" + hash(PASSWORD, SALT) + "' WHERE account = '" + ACCOUNT + "'");
        accountCache.invalidate(ACCOUNT);
        clock.advanceSeconds(30);
        ApiException second = assertThrows(ApiException.class, () -> loginService.login(loginBo(LoginDevice.WEB_PC), null));
        String tokenB = (String) ((Map<?, ?>) second.data()).get("challengeToken");
        service.toggle(ACCOUNT, false, totp.codeAt(secret, totp.currentStep()));
        assertFalse(service.isLoginChallengeActive(tokenB));
        assertThrows(ApiException.class, () -> service.verifyLogin(tokenB, totp.codeAt(secret, totp.currentStep())));
    }

    @Test
    void setupPasswordFailuresShareLoginThrottleChallengeLockAndReset() {
        for (int i = 0; i < 2; i++) {
            ApiException wrong = assertThrows(ApiException.class,
                    () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password"), IP));
            assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, wrong.errorCode());
            assertNull(db.selectEnrollment(ACCOUNT), "密码错误不得生成待确认材料");
        }
        assertNotNull(db.selectThrottle(ACCOUNT));
        assertEquals(2, db.selectThrottle(ACCOUNT).getFailCount());
        assertEquals(IP, db.selectThrottle(ACCOUNT).getLastFailIp(), "Setup 的失败必须计入同一账号/IP限流");

        ApiException third = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password"), IP));
        assertEquals(ErrorCode.LOGIN_CHALLENGE_REQUIRED, third.errorCode());
        Map<?, ?> challengeData = (Map<?, ?>) third.data();
        assertEquals("t***@test.local", challengeData.get("email"));
        assertEquals(true, challengeData.get("codeSent"));
        assertEquals(60L, challengeData.get("retryAfterSeconds"));
        String emailCode = sentCode.get();
        assertNotNull(emailCode);

        ApiException noCode = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP));
        assertEquals(ErrorCode.LOGIN_CHALLENGE_REQUIRED, noCode.errorCode());
        assertEquals(false, ((Map<?, ?>) noCode.data()).get("codeSent"));
        assertNull(db.selectEnrollment(ACCOUNT), "限流挑战态不得生成绑定材料");

        TwoFactorSetupVO withCode = setupRequest("wrong-password");
        withCode.setVerifyCode(emailCode);
        ApiException wrongAfterCode = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, withCode, IP));
        assertEquals(ErrorCode.CURRENT_PASSWORD_INVALID, wrongAfterCode.errorCode());

        ApiException lockedFailure = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest("wrong-password"), IP));
        assertEquals(ErrorCode.LOGIN_LOCKED, lockedFailure.errorCode());
        ApiException lockedCorrect = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP));
        assertEquals(ErrorCode.LOGIN_LOCKED, lockedCorrect.errorCode(), "锁定期间正确密码也须等待");
        assertNull(db.selectEnrollment(ACCOUNT));

        clock.advanceSeconds(601);
        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP);
        assertTrue(material.otpauthUri().startsWith("otpauth://totp/"));
        assertNull(db.selectThrottle(ACCOUNT), "正确密码成功清除账号限流行");
    }

    @Test
    void setupHonorsExistingIpCooldownAndRejectsUnavailableClientIp() {
        ipThrottle.put(IP, new IpThrottleState(clock.millis(), 10, clock.millis() + 120_000L));
        ApiException cooling = assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP));
        assertEquals(ErrorCode.LOGIN_IP_THROTTLED, cooling.errorCode());
        assertEquals(120L, ((Map<?, ?>) cooling.data()).get("retryAfterSeconds"));
        assertEquals(ErrorCode.IP_UNAVAILABLE, assertThrows(ApiException.class,
                () -> service.beginSetup(ACCOUNT, setupRequest(PASSWORD), null)).errorCode());
        assertNull(db.selectEnrollment(ACCOUNT), "限流或非法IP拒绝不得生成绑定材料");
    }

    @Test
    void confirmRejectsLegacyPendingWhenAlreadyBoundEvenIfPendingExpired() {
        enableWithCurrentSession();
        AccountTwoFactorPO before = db.selectTwoFactor(ACCOUNT);
        String credentialId = before.getCredentialId();
        byte[] sealed = before.getSecretCiphertext().clone();
        Long usedStep = before.getLastUsedStep();
        for (long expiresAt : new long[]{clock.millis() - 1, clock.millis() + 60_000}) {
            TwoFactorEnrollmentPO legacy = new TwoFactorEnrollmentPO();
            legacy.setAccount(ACCOUNT);
            legacy.setCredentialId(UUID.randomUUID().toString());
            legacy.setSecretCiphertext(new byte[]{1, 2, 3});
            legacy.setKeyVersion(1);
            legacy.setCreatedAt(clock.millis() - 1000);
            legacy.setExpiresAt(expiresAt);
            assertEquals(1, db.enrollmentMapper().insert(legacy));

            assertEquals(ErrorCode.TWO_FACTOR_ALREADY_BOUND, assertThrows(ApiException.class,
                    () -> service.confirm(ACCOUNT, "000000")).errorCode(),
                    "已有绑定优先于遗留pending的过期判断");
            assertNull(db.selectEnrollment(ACCOUNT), "遗留待确认行必须清理");
            AccountTwoFactorPO after = db.selectTwoFactor(ACCOUNT);
            assertEquals(credentialId, after.getCredentialId());
            assertArrayEquals(sealed, after.getSecretCiphertext());
            assertEquals(usedStep, after.getLastUsedStep());
            assertTrue(after.getEnabled());
        }
    }

    @Test
    void pauseResumeAndUnbindRevokeOtherSessionsButKeepCurrent() {
        String secret = enableWithCurrentSession();
        StpUtil.login(ACCOUNT, "web_pc");
        String pc = StpUtil.getTokenValue();
        StpUtil.login(ACCOUNT, "game");
        String game = StpUtil.getTokenValue();
        StpUtil.login(ACCOUNT, "web_mobile");
        String current = StpUtil.getTokenValue();
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(pc));
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(game));
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(current));

        clock.advanceSeconds(30);
        service.toggle(ACCOUNT, false, totp.codeAt(secret, totp.currentStep()));
        assertNull(StpUtil.getLoginIdByToken(pc), "暂停撤销其他网页会话");
        assertNull(StpUtil.getLoginIdByToken(game), "暂停撤销游戏会话");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(current), "暂停保留当前会话");
        assertEquals(current, StpUtil.getTokenValue());

        StpUtil.login(ACCOUNT, "game");
        String gameCurrent = StpUtil.getTokenValue();
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(current), "保留的原当前会话仍有效");
        clock.advanceSeconds(30);
        service.toggle(ACCOUNT, true, totp.codeAt(secret, totp.currentStep()));
        assertNull(StpUtil.getLoginIdByToken(current), "恢复启用同样撤销其他会话");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(gameCurrent), "恢复保留发起请求的当前会话");

        StpUtil.login(ACCOUNT, "web_mobile");
        String currentForUnbind = StpUtil.getTokenValue();
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(gameCurrent), "解绑前其他会话仍有效");
        clock.advanceSeconds(30);
        service.unbind(ACCOUNT, totp.codeAt(secret, totp.currentStep()));
        assertNull(StpUtil.getLoginIdByToken(gameCurrent), "解绑撤销其他会话");
        assertEquals(ACCOUNT, StpUtil.getLoginIdByToken(currentForUnbind), "解绑保留当前会话");
        assertEquals(currentForUnbind, StpUtil.getTokenValue());
    }

    @Test
    void wrongToggleAndUnbindCodesShareTotpCooldownAndSuccessClearsFailures() {
        String secret = enableWithCurrentSession();
        clock.advanceSeconds(30);
        String wrong = totp.codeAt(secret, totp.currentStep()).equals("000000") ? "000001" : "000000";
        for (int i = 1; i <= 9; i++) {
            assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                    () -> service.toggle(ACCOUNT, false, wrong)).errorCode(), "第" + i + "次错误动态码");
        }
        ApiException locked = assertThrows(ApiException.class, () -> service.toggle(ACCOUNT, false, wrong));
        assertEquals(ErrorCode.TWO_FACTOR_THROTTLED, locked.errorCode(), "第10次错误触发429005");
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));
        for (int i = 1; i <= 2; i++) {
            assertEquals(ErrorCode.TWO_FACTOR_THROTTLED, assertThrows(ApiException.class,
                    () -> service.toggle(ACCOUNT, false, totp.codeAt(secret, totp.currentStep()))).errorCode(),
                    "冷却期即使动态码正确也不得暂停");
        }
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));

        clock.advanceSeconds(601);
        service.toggle(ACCOUNT, false, totp.codeAt(secret, totp.currentStep()));
        assertEquals(TwoFactorStatus.PAUSED, service.status(ACCOUNT));
        clock.advanceSeconds(30);
        String wrongResume = totp.codeAt(secret, totp.currentStep()).equals("000000") ? "000001" : "000000";
        assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                () -> service.toggle(ACCOUNT, true, wrongResume)).errorCode(), "成功后失败计数必须清零，不得沿用上次锁定");
        service.toggle(ACCOUNT, true, totp.codeAt(secret, totp.currentStep()));
        assertEquals(TwoFactorStatus.ENABLED, service.status(ACCOUNT));

        clock.advanceSeconds(30);
        String wrongUnbind = totp.codeAt(secret, totp.currentStep()).equals("000000") ? "000001" : "000000";
        for (int i = 1; i <= 9; i++) {
            assertEquals(ErrorCode.TWO_FACTOR_INVALID, assertThrows(ApiException.class,
                    () -> service.unbind(ACCOUNT, wrongUnbind)).errorCode(), "Unbind第" + i + "次错误动态码");
        }
        assertEquals(ErrorCode.TWO_FACTOR_THROTTLED, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, wrongUnbind)).errorCode(), "Unbind共享429005冷却");
        assertNotNull(db.selectTwoFactor(ACCOUNT), "冷却错误不得删除绑定");
        assertEquals(ErrorCode.TWO_FACTOR_THROTTLED, assertThrows(ApiException.class,
                () -> service.unbind(ACCOUNT, totp.codeAt(secret, totp.currentStep()))).errorCode(),
                "冷却期正确动态码也不能解绑");
        clock.advanceSeconds(601);
        service.unbind(ACCOUNT, totp.codeAt(secret, totp.currentStep()));
        assertEquals(TwoFactorStatus.DISABLED, service.status(ACCOUNT));
        assertNull(db.selectTwoFactor(ACCOUNT));
    }

    private String enableWithCurrentSession() {
        TwoFactorSetupResponseVO material = service.beginSetup(ACCOUNT, setupRequest(PASSWORD), IP);
        service.confirm(ACCOUNT, totp.codeAt(material.manualKey(), totp.currentStep()));
        return material.manualKey();
    }

    private TwoFactorSetupVO setupRequest(String password) {
        TwoFactorSetupVO vo = new TwoFactorSetupVO();
        vo.setPassword(password);
        return vo;
    }

    private UserConfigServiceImpl userConfig() {
        LoadingCache<String, UserConfigPO> configCache = Caffeine.newBuilder().build(UserConfigPO::defaults);
        return new UserConfigServiceImpl(null, configCache, service);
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
