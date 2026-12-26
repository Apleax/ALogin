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
import xyz.apleax.ALogin.Config.VerifyCodeRateLimitProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Service.TwoFactor.AccountLockGuard;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01：LoginServiceImpl 登录编排回归（真实 H2 账号表 + 真实 MyBatis-Plus 更新 + 真实 Sa-Token 签发）。
 * <p>
 * 覆盖：
 * <ul>
 *     <li>M2：基岩表单密码登录（X-ALogin-Key 校验通过后由 Account 置 {@code internalProxy=true}，accountType
 *         仍是 EMAIL/ACCOUNT）不写 {@code last_login_ip}；正常网页/临时 Token 的 game 登录仍写；</li>
 *     <li>M3：device 缺省回退 web_pc；web_mobile 使用独立键；</li>
 *     <li>A：game 键登录返回的 SaTokenInfo 为 game、tokenTimeout/tokenActiveTimeout≈86400；web 键仍为 2592000/172800；
 *         同端互斥、跨端互不顶。</li>
 * </ul>
 */
class LoginServiceImplTest {
    private static final String PASSWORD = "Passw0rd!123";
    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private static final long GLOBAL_WEB_TIMEOUT = 2_592_000L;
    private static final long GLOBAL_WEB_ACTIVE_TIMEOUT = 172_800L;

    @TempDir
    Path tempDir;

    private TestAccountDb db;
    private IAccountService accountService;
    private LoadingCache<String, AccountPO> accountCache;
    private LoadingCache<AccountIndexCache, String> accountIndexCache;
    private PepperService pepper;
    private LoginServiceImpl service;
    private AccountLoginStateService loginStateService;

    private Boolean originalConcurrent;
    private Boolean originalShare;
    private long originalTimeout;
    private long originalActiveTimeout;
    private Boolean originalDynamic;
    private Boolean originalAutoRenew;

    @BeforeEach
    void setUp() {
        // 与生产 app.yml 一致的 Sa-Token 全局配置（web 全局 30 天/2 天；开启动态 activeTimeout）
        SaTokenConfig cfg = SaManager.getConfig();
        originalConcurrent = cfg.getIsConcurrent();
        originalShare = cfg.getIsShare();
        originalTimeout = cfg.getTimeout();
        originalActiveTimeout = cfg.getActiveTimeout();
        originalDynamic = cfg.getDynamicActiveTimeout();
        originalAutoRenew = cfg.getAutoRenew();
        cfg.setIsConcurrent(false).setIsShare(false)
                .setTimeout(GLOBAL_WEB_TIMEOUT).setActiveTimeout(GLOBAL_WEB_ACTIVE_TIMEOUT)
                .setDynamicActiveTimeout(true).setAutoRenew(true);
        SaTokenContextMockUtil.setMockContext();

        db = new TestAccountDb();
        accountService = db.accountService(null);
        accountCache = Caffeine.newBuilder().maximumSize(64).build(key -> db.selectByAccount(key));
        accountIndexCache = Caffeine.newBuilder().maximumSize(64).build(index -> {
            if (index.index() == AccountType.EMAIL) {
                AccountPO po = db.selectByEmail(index.value());
                return po == null ? null : po.getAccount();
            }
            if (index.index() == AccountType.ACCOUNT) {
                AccountPO po = db.selectByAccount(index.value());
                return po == null ? null : po.getAccount();
            }
            return null;
        });

        PasswordEncryptor fakeArgon2 = new PasswordEncryptor() {
            @Override
            public String encrypt(String password, String salt) {
                return hash(password, salt);
            }

            @Override
            public String algorithmName() {
                return "ARGON2";
            }
        };
        EncryptorSelector selector = new EncryptorSelector(List.of(fakeArgon2));
        Argon2Gate gate = new Argon2Gate(2, 5_000);
        pepper = new PepperService(false, tempDir.resolve("peppers.json"), new PepperService.AccountCounter() {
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

        // 限流开关关闭（LoginThrottleProperties 静态字段未注入 → enabled=false）：相关方法不触库、仅做 no-op；
        // 这里传入的 mapper 服务为 null 是安全的，因为 enabled=false 时所有调用在触库前返回。
        Cache<String, IpThrottleState> ipThrottleCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(10)).build();
        Cache<String, IpSendQuota> ipSendQuotaCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofHours(24)).build();
        LoadingCache<VerifyCodeKey, VerifyCodePOJO> verifyCodeCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(30))
                .build(key -> new VerifyCodePOJO("ABCD", null));
        VerifyCodeQuotaService quotaService = new VerifyCodeQuotaService(new VerifyCodeRateLimitProperties());
        LoginThrottleService throttle = new LoginThrottleService(null, new LoginThrottleProperties(), accountCache,
                ipThrottleCache, ipSendQuotaCache, verifyCodeCache, quotaService);
        PepperUpgradeWriter writer = new PepperUpgradeWriter(accountService, accountCache);
        loginStateService = new AccountLoginStateService(db.loginStateService());
        LoginSessionCompleter completer = new LoginSessionCompleter(loginStateService);
        service = new LoginServiceImpl(accountCache, accountIndexCache, fakeArgon2, selector,
                pepper, gate, throttle, writer, loginStateService, null, new AccountLockGuard(), completer);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        SaTokenConfig cfg = SaManager.getConfig();
        cfg.setIsConcurrent(originalConcurrent).setIsShare(originalShare)
                .setTimeout(originalTimeout).setActiveTimeout(originalActiveTimeout)
                .setDynamicActiveTimeout(originalDynamic).setAutoRenew(originalAutoRenew);
        SaTokenContextMockUtil.clearContext();
    }

    // ────────────────────────────── M2：基岩表单登录（内部密钥）不污染 last_login_ip ──────────────────────────────

    @Test
    void bedrockFormLoginViaInternalProxySkipsLastLoginIpAndIssuesShortLivedGameToken() {
        insertAccount("b5m20001", "b5-bedrock-form@test.local", null);
        // 基岩表单密码登录：accountType=EMAIL（不是 BEDROCK_XUID），由 Account 校验 X-ALogin-Key 后置 internalProxy=true
        LoginBO bo = passwordLogin("b5-bedrock-form@test.local", "198.51.100.20");
        bo.setDevice(LoginDevice.GAME);
        bo.setInternalProxy(true);

        SaTokenInfo info = service.login(bo, null);

        AccountLoginStatePO state = db.selectLoginState("b5m20001");
        assertNotNull(state, "内部代发登录也应创建登录态行");
        assertNull(state.getLastLoginIp(),
                "内部密钥代发的基岩表单登录不得把扩展机 IP 写进 last_login_ip");
        assertNotNull(state.getLastLoginTime(), "每次成功登录都应写 last_login_time");
        assertNull(db.selectLegacyLastLoginIp("b5m20001"), "旧 account.last_login_ip 不再写入");
        assertEquals("game", info.getLoginDeviceType());
        assertNear("game tokenTimeout", 86_400L, info.getTokenTimeout());
        assertNear("game tokenActiveTimeout", 86_400L, info.getTokenActiveTimeout());
        assertEquals("game", StpUtil.getLoginDeviceTypeByToken(info.getTokenValue()));
        assertEquals("email", StpUtil.getTokenSession().get("loginMethod"), "loginMethod 仍按实际凭证类型记录");
    }

    @Test
    void internalProxySkipsLastLoginIpEvenWithExistingWebSessionOnDifferentIp() {
        // 旧 last_login_ip 是玩家真实 IP；本次基岩请求来自扩展机 IP，且浏览器还带着同账号 web_pc AToken
        insertAccount("b5m20002", "b5-bedrock-existing@test.local", "10.0.0.9");
        LoginBO web = passwordLogin("b5-bedrock-existing@test.local", "10.0.0.9");
        web.setDevice(LoginDevice.WEB_PC);
        SaTokenInfo webInfo = service.login(web, null);
        assertEquals("web_pc", webInfo.getLoginDeviceType());

        LoginBO bedrock = passwordLogin("b5-bedrock-existing@test.local", "198.51.100.77");
        bedrock.setDevice(LoginDevice.GAME);
        bedrock.setInternalProxy(true);
        SaTokenInfo gameInfo = service.login(bedrock, null);

        assertEquals("10.0.0.9", db.selectLoginState("b5m20002").getLastLoginIp(),
                "异地登录场景：即使旧 web 会话被 logout，internalProxy 登录也不得写入扩展机 IP");
        assertTrue(db.selectLoginState("b5m20002").getLastLoginTime() > 0, "内部代发登录仍更新最后登录时间");
        assertEquals("game", gameInfo.getLoginDeviceType());
        assertNear("game tokenActiveTimeout", 86_400L, gameInfo.getTokenActiveTimeout());
        assertNull(StpUtil.getLoginIdByToken(webInfo.getTokenValue()), "既有异地登录行为不变：旧 web 会话被 logout");
        assertEquals("b5m20002", StpUtil.getLoginIdByToken(gameInfo.getTokenValue()));
    }

    @Test
    void nonProxyGameLoginWritesLastLoginIp() {
        insertAccount("b5m20003", "b5-game-token@test.local", null);
        // 进服临时 Token 路径 / 关卡登录：internalProxy=false（有效临时 Token 优先级更高，不置内部标记）
        LoginBO bo = passwordLogin("b5-game-token@test.local", "203.0.113.31");
        bo.setDevice(LoginDevice.GAME);
        bo.setInternalProxy(false);

        SaTokenInfo info = service.login(bo, null);

        AccountLoginStatePO state = db.selectLoginState("b5m20003");
        assertNotNull(state);
        assertEquals("203.0.113.31", state.getLastLoginIp(),
                "非内部代发的 game 登录（临时 Token/login 指令/正版）仍正常记录玩家 IP");
        assertNotNull(state.getLastLoginTime(), "成功登录写 last_login_time");
        assertNull(db.selectLegacyLastLoginIp("b5m20003"), "新代码不再写旧 account.last_login_ip");
        assertEquals("game", info.getLoginDeviceType());
        assertNear("game tokenTimeout", 86_400L, info.getTokenTimeout());
        assertNear("game tokenActiveTimeout", 86_400L, info.getTokenActiveTimeout());
    }

    // ────────────────────────────── M3 + A：网页键与默认设备 ──────────────────────────────

    @Test
    void webPcLoginWritesLastLoginIpAndKeepsGlobalWebTtl() {
        insertAccount("b5m20004", "b5-web-pc@test.local", null);
        LoginBO bo = passwordLogin("b5-web-pc@test.local", "203.0.113.41");
        bo.setDevice(LoginDevice.WEB_PC);

        SaTokenInfo info = service.login(bo, null);

        AccountLoginStatePO state = db.selectLoginState("b5m20004");
        assertEquals("203.0.113.41", state.getLastLoginIp());
        assertNotNull(state.getLastLoginTime());
        assertEquals("web_pc", info.getLoginDeviceType());
        assertNear("web_pc tokenTimeout", GLOBAL_WEB_TIMEOUT, info.getTokenTimeout());
        assertNear("web_pc tokenActiveTimeout", GLOBAL_WEB_ACTIVE_TIMEOUT, info.getTokenActiveTimeout());
    }

    @Test
    void webMobileLoginUsesWebMobileKeyAndKeepsGlobalWebTtl() {
        insertAccount("b5m20005", "b5-web-mobile@test.local", null);
        LoginBO bo = passwordLogin("b5-web-mobile@test.local", "203.0.113.42");
        bo.setDevice(LoginDevice.WEB_MOBILE);

        SaTokenInfo info = service.login(bo, null);

        assertEquals("203.0.113.42", db.selectLoginState("b5m20005").getLastLoginIp());
        assertEquals("web_mobile", info.getLoginDeviceType());
        assertNear("web_mobile tokenTimeout", GLOBAL_WEB_TIMEOUT, info.getTokenTimeout());
        assertNear("web_mobile tokenActiveTimeout", GLOBAL_WEB_ACTIVE_TIMEOUT, info.getTokenActiveTimeout());
    }

    @Test
    void loginUpdatesLoginStateWithoutInvalidatingAccountCache() {
        insertAccount("b5m20008", "b5-cache@test.local", "10.0.0.1");
        AccountPO cachedBefore = accountCache.get("b5m20008");
        assertNotNull(cachedBefore);
        long before = System.currentTimeMillis();

        LoginBO bo = passwordLogin("b5-cache@test.local", "203.0.113.60");
        service.login(bo, null);

        long after = System.currentTimeMillis();
        assertSame(cachedBefore, accountCache.get("b5m20008"),
                "登录只写 account_login_state，不得使 AccountCache 失效重载");
        AccountLoginStatePO state = db.selectLoginState("b5m20008");
        assertEquals("203.0.113.60", state.getLastLoginIp());
        assertTrue(state.getLastLoginTime() >= before && state.getLastLoginTime() <= after,
                "last_login_time 应为本次成功登录的毫秒时间戳");
        assertEquals("10.0.0.1", db.selectLegacyLastLoginIp("b5m20008"), "旧列保留原值不再更新");
    }

    @Test
    void sameIpSameDeviceReuseUpdatesLastLoginTimeOnly() {
        insertAccount("b5m20009", "b5-reuse@test.local", null);
        LoginBO first = passwordLogin("b5-reuse@test.local", "203.0.113.70");
        SaTokenInfo firstInfo = service.login(first, null);
        AccountPO cached = accountCache.get("b5m20009");
        assertNotNull(cached);

        // 把已有登录时间改成旧值，验证复用快捷路径仍会把它更新到当前时间
        db.exec("UPDATE account_login_state SET last_login_time = 1000 WHERE account = 'b5m20009'");
        long beforeReuse = System.currentTimeMillis();
        SaTokenInfo secondInfo = service.login(passwordLogin("b5-reuse@test.local", "203.0.113.70"), null);

        assertSame(cached, accountCache.get("b5m20009"), "同 IP 复用不写账号表、不失效 AccountCache");
        assertEquals(firstInfo.getTokenValue(), secondInfo.getTokenValue(), "同账号同 IP 同设备复用当前会话");
        AccountLoginStatePO state = db.selectLoginState("b5m20009");
        assertEquals("203.0.113.70", state.getLastLoginIp());
        assertTrue(state.getLastLoginTime() >= beforeReuse, "复用快捷路径也要更新 last_login_time");
    }

    @Test
    void missingDeviceDefaultsToWebPc() {
        insertAccount("b5m20006", "b5-default-web@test.local", null);
        LoginBO bo = passwordLogin("b5-default-web@test.local", "203.0.113.43");
        bo.setDevice(null);

        SaTokenInfo info = service.login(bo, null);

        assertEquals("web_pc", info.getLoginDeviceType(), "LoginServiceImpl 缺省设备应为 web_pc");
        assertNear("web_pc tokenTimeout", GLOBAL_WEB_TIMEOUT, info.getTokenTimeout());
        assertNear("web_pc tokenActiveTimeout", GLOBAL_WEB_ACTIVE_TIMEOUT, info.getTokenActiveTimeout());
    }

    // ────────────────────────────── 三键并存：game 不顶网页、网页不顶 game ──────────────────────────────

    @Test
    void gameWebPcAndWebMobileSessionsCoexistAndGameLoginDoesNotReplaceWeb() {
        insertAccount("b5m20007", "b5-coexist@test.local", null);

        LoginBO pc = passwordLogin("b5-coexist@test.local", "203.0.113.50");
        pc.setDevice(LoginDevice.WEB_PC);
        SaTokenInfo pcInfo = service.login(pc, null);

        LoginBO mobile = passwordLogin("b5-coexist@test.local", "203.0.113.50");
        mobile.setDevice(LoginDevice.WEB_MOBILE);
        SaTokenInfo mobileInfo = service.login(mobile, null);

        LoginBO game = passwordLogin("b5-coexist@test.local", "203.0.113.50");
        game.setDevice(LoginDevice.GAME);
        SaTokenInfo gameInfo = service.login(game, null);

        assertEquals("web_pc", pcInfo.getLoginDeviceType());
        assertEquals("web_mobile", mobileInfo.getLoginDeviceType());
        assertEquals("game", gameInfo.getLoginDeviceType());
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(pcInfo.getTokenValue()), "game 登录不得顶掉 web_pc");
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(mobileInfo.getTokenValue()), "game 登录不得顶掉 web_mobile");
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(gameInfo.getTokenValue()));

        // 新 game 登录只顶旧 game（换 IP 以避开"同 IP 同设备复用当前会话"快捷分支，真正签发新 AToken）
        LoginBO game2 = passwordLogin("b5-coexist@test.local", "203.0.113.51");
        game2.setDevice(LoginDevice.GAME);
        SaTokenInfo gameInfo2 = service.login(game2, null);
        assertNull(StpUtil.getLoginIdByToken(gameInfo.getTokenValue()), "同 game 键新登录应顶掉旧 game AToken");
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(gameInfo2.getTokenValue()));
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(pcInfo.getTokenValue()));
        assertEquals("b5m20007", StpUtil.getLoginIdByToken(mobileInfo.getTokenValue()));
        assertEquals("game", gameInfo2.getLoginDeviceType());
        assertNear("新 game tokenTimeout", 86_400L, gameInfo2.getTokenTimeout());
    }

    // ────────────────────────────── 夹具 ──────────────────────────────

    private static String hash(String password, String salt) {
        return "testhash:" + password + ":" + salt;
    }

    private LoginBO passwordLogin(String email, String realIp) {
        LoginBO bo = new LoginBO();
        bo.setAccount_type(AccountType.EMAIL);
        bo.setEmail(email);
        bo.setPassword(PASSWORD);
        bo.setReal_ip(realIp);
        bo.setDevice(null);
        return bo;
    }

    private void insertAccount(String account, String email, String lastLoginIp) {
        AccountPO po = new AccountPO();
        po.setAccount(account);
        po.setEmail(email);
        po.setNickName("n" + account);
        po.setPassword(hash(PASSWORD, SALT));
        po.setSalt(SALT);
        po.setAlgorithm("ARGON2");
        po.setRegistrationTime(System.currentTimeMillis() / 1000);
        po.setMcUuid(UUID.randomUUID());
        assertEquals(1, db.mapper().insert(po));
        if (lastLoginIp != null) {
            // 模拟 1.8.0 老库：旧列有值，且已由 v3 回填到 account_login_state
            db.exec("UPDATE account SET last_login_ip = '" + lastLoginIp + "' WHERE account = '" + account + "'");
            db.insertLoginState(account, lastLoginIp, null);
        }
        assertNotNull(db.selectByAccount(account));
    }

    private static void assertNear(String what, long expected, long actual) {
        assertTrue(actual <= expected && actual > expected - 30L,
                what + " 期望≈" + expected + "，实际=" + actual);
    }
}
