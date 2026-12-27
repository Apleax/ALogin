package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.LoginDevice;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01 A：game 键 AToken 生命周期策略（默认 86400s/86400s、可选配置缺省/非法回退、真实 Sa-Token 短 TTL 行为）。
 * <p>
 * 用真实 Sa-Token 1.46（mock context + 默认内存 DAO）与短 TTL（1s）验证：绝对过期、闲置冻结、
 * 动态 activeTimeout 开关生效前后差异、web 键仍按全局 30 天/2 天、跨键互不顶。不等待真实 1 天。
 */
class GameATokenPolicyTest {
    private static final long GLOBAL_WEB_TIMEOUT = 2_592_000L;
    private static final long GLOBAL_WEB_ACTIVE_TIMEOUT = 172_800L;

    private Boolean originalConcurrent;
    private Boolean originalShare;
    private long originalTimeout;
    private long originalActiveTimeout;
    private Boolean originalDynamic;
    private Boolean originalAutoRenew;

    @BeforeEach
    void setUp() {
        SaTokenConfig cfg = SaManager.getConfig();
        originalConcurrent = cfg.getIsConcurrent();
        originalShare = cfg.getIsShare();
        originalTimeout = cfg.getTimeout();
        originalActiveTimeout = cfg.getActiveTimeout();
        originalDynamic = cfg.getDynamicActiveTimeout();
        originalAutoRenew = cfg.getAutoRenew();
        // 与生产 app.yml 一致：同端互斥（is-concurrent=false）、不共享（is-share=false）、
        // web 全局 30 天 / 2 天闲置、开启动态 activeTimeout、自动续签
        cfg.setIsConcurrent(false).setIsShare(false)
                .setTimeout(GLOBAL_WEB_TIMEOUT).setActiveTimeout(GLOBAL_WEB_ACTIVE_TIMEOUT)
                .setDynamicActiveTimeout(true).setAutoRenew(true);
        SaTokenContextMockUtil.setMockContext();
    }

    @AfterEach
    void tearDown() {
        SaTokenConfig cfg = SaManager.getConfig();
        cfg.setIsConcurrent(originalConcurrent).setIsShare(originalShare)
                .setTimeout(originalTimeout).setActiveTimeout(originalActiveTimeout)
                .setDynamicActiveTimeout(originalDynamic).setAutoRenew(originalAutoRenew);
        SaTokenContextMockUtil.clearContext();
    }

    // ────────────────────────────── 配置解析：缺省/非法回退默认 ──────────────────────────────

    @Test
    void defaultsAreOneDayForGameToken() {
        Map<String, String> empty = Map.of();
        assertEquals(86_400L, GameATokenPolicy.timeoutSeconds(empty::get));
        assertEquals(86_400L, GameATokenPolicy.activeTimeoutSeconds(empty::get));
        assertEquals(86_400L, GameATokenPolicy.timeoutSeconds(null));
        assertEquals(86_400L, GameATokenPolicy.activeTimeoutSeconds(null));
        assertEquals(86_400L, GameATokenPolicy.DEFAULT_TIMEOUT_SECONDS);
        assertEquals(86_400L, GameATokenPolicy.DEFAULT_ACTIVE_TIMEOUT_SECONDS);
    }

    @Test
    void optionalConfigValuesAreReadFromGameAtokenNamespace() {
        Map<String, String> configured = Map.of(
                GameATokenPolicy.CONFIG_TIMEOUT_KEY, "120",
                GameATokenPolicy.CONFIG_ACTIVE_TIMEOUT_KEY, " 60 ");
        assertEquals("Security.game-atoken.timeout-seconds", GameATokenPolicy.CONFIG_TIMEOUT_KEY);
        assertEquals("Security.game-atoken.active-timeout-seconds", GameATokenPolicy.CONFIG_ACTIVE_TIMEOUT_KEY);
        assertEquals(120L, GameATokenPolicy.timeoutSeconds(configured::get));
        assertEquals(60L, GameATokenPolicy.activeTimeoutSeconds(configured::get));
        // 两项独立缺省：只配 timeout 时 active 仍回退默认
        Map<String, String> onlyTimeout = Map.of(GameATokenPolicy.CONFIG_TIMEOUT_KEY, "300");
        assertEquals(300L, GameATokenPolicy.timeoutSeconds(onlyTimeout::get));
        assertEquals(86_400L, GameATokenPolicy.activeTimeoutSeconds(onlyTimeout::get));
    }

    @Test
    void missingOrInvalidConfigFallsBackToDefaults() {
        for (String invalid : new String[]{null, "", "   ", "abc", "0", "-1", "-86400", "1.5", "99999999999999999999999"}) {
            Map<String, String> cfg = new java.util.HashMap<>();
            cfg.put(GameATokenPolicy.CONFIG_TIMEOUT_KEY, invalid);
            cfg.put(GameATokenPolicy.CONFIG_ACTIVE_TIMEOUT_KEY, invalid);
            assertEquals(86_400L, GameATokenPolicy.timeoutSeconds(cfg::get), "非法 timeout 应回退默认: " + invalid);
            assertEquals(86_400L, GameATokenPolicy.activeTimeoutSeconds(cfg::get), "非法 active-timeout 应回退默认: " + invalid);
        }
        assertEquals(86_400L, GameATokenPolicy.parsePositiveSeconds("12x", 86_400L));
        assertEquals(42L, GameATokenPolicy.parsePositiveSeconds(" 42 ", 86_400L));
    }

    @Test
    void loginParameterBuildsGameDeviceWithConfiguredTimeoutsAndGlobalConcurrencyDefaults() {
        SaLoginParameter parameter = GameATokenPolicy.loginParameter(120, 60);
        assertEquals(LoginDevice.GAME.getKey(), parameter.getDeviceType());
        assertEquals(120L, parameter.getTimeout());
        assertEquals(60L, parameter.getActiveTimeout());
        assertEquals(Boolean.FALSE, parameter.getIsConcurrent(), "不得改变全局同端互斥策略");
        assertEquals(Boolean.FALSE, parameter.getIsShare(), "不得改变全局不共享 token 策略");

        // 显式非正值回退默认
        SaLoginParameter fallback = GameATokenPolicy.loginParameter(0, -5);
        assertEquals(86_400L, fallback.getTimeout());
        assertEquals(86_400L, fallback.getActiveTimeout());
    }

    // ────────────────────────────── 默认值：game=86400/86400，web=2592000/172800 ──────────────────────────────

    @Test
    void defaultGameLoginIssues86400SecondTokenWhileWebKeysKeepGlobalTtl() {
        String account = "ttl-default-1";

        // game 键（Login?token= / /l / 正版 / 基岩统一入口）
        GameATokenPolicy.login(account);
        String gameToken = StpUtil.getTokenValue();
        SaTokenInfo gameInfo = StpUtil.getTokenInfo();
        assertNotNull(gameToken);
        assertEquals("game", gameInfo.getLoginDeviceType());
        assertEquals("game", StpUtil.getLoginDeviceTypeByToken(gameToken));
        assertNear("game tokenTimeout", 86_400L, gameInfo.getTokenTimeout());
        assertNear("game tokenActiveTimeout（需 dynamic-active-timeout=true 才生效）", 86_400L, gameInfo.getTokenActiveTimeout());
        assertNear("getTokenTimeout(gameToken)", 86_400L, StpUtil.getTokenTimeout(gameToken));

        // web_pc 键：全局 30 天 / 2 天
        StpUtil.login(account, LoginDevice.WEB_PC.getKey());
        String pcToken = StpUtil.getTokenValue();
        SaTokenInfo pcInfo = StpUtil.getTokenInfo();
        assertEquals("web_pc", pcInfo.getLoginDeviceType());
        assertNear("web_pc tokenTimeout", GLOBAL_WEB_TIMEOUT, pcInfo.getTokenTimeout());
        assertNear("web_pc tokenActiveTimeout", GLOBAL_WEB_ACTIVE_TIMEOUT, pcInfo.getTokenActiveTimeout());

        // web_mobile 键：同样全局 30 天 / 2 天
        StpUtil.login(account, LoginDevice.WEB_MOBILE.getKey());
        String mobileToken = StpUtil.getTokenValue();
        SaTokenInfo mobileInfo = StpUtil.getTokenInfo();
        assertEquals("web_mobile", mobileInfo.getLoginDeviceType());
        assertNear("web_mobile tokenTimeout", GLOBAL_WEB_TIMEOUT, mobileInfo.getTokenTimeout());
        assertNear("web_mobile tokenActiveTimeout", GLOBAL_WEB_ACTIVE_TIMEOUT, mobileInfo.getTokenActiveTimeout());

        // 三键并存互不顶（跨端不互顶；同端新登录才顶旧）
        assertEquals(account, StpUtil.getLoginIdByToken(gameToken));
        assertEquals(account, StpUtil.getLoginIdByToken(pcToken));
        assertEquals(account, StpUtil.getLoginIdByToken(mobileToken));
        assertEquals(3, StpUtil.getTokenValueListByLoginId(account).size());

        // 同 game 键新登录只顶旧 game（Java/基岩同键），web 两键不受影响
        GameATokenPolicy.login(account);
        String newGameToken = StpUtil.getTokenValue();
        assertNotEquals(gameToken, newGameToken);
        assertNull(StpUtil.getLoginIdByToken(gameToken), "同 game 键新登录应顶掉旧 game 键 AToken");
        assertEquals(account, StpUtil.getLoginIdByToken(newGameToken));
        assertEquals(account, StpUtil.getLoginIdByToken(pcToken), "game 新登录不得顶掉 web_pc");
        assertEquals(account, StpUtil.getLoginIdByToken(mobileToken), "game 新登录不得顶掉 web_mobile");
    }

    // ────────────────────────────── 短 TTL：绝对过期 / 闲置冻结 / web 不受影响 ──────────────────────────────

    @Test
    void shortAbsoluteTimeoutExpiresGameTokenButWebTokenSurvives() throws InterruptedException {
        String account = "ttl-short-abs";

        StpUtil.login(account, LoginDevice.WEB_PC.getKey());
        String pcToken = StpUtil.getTokenValue();

        // 仅通过资源级配置缩短 game 键 AToken 绝对有效期（测试用 1s，不等待真实的 1 天）
        StpUtil.login(account, GameATokenPolicy.loginParameter(1, 30));
        String shortGameToken = StpUtil.getTokenValue();
        assertEquals("game", StpUtil.getLoginDeviceTypeByToken(shortGameToken));
        assertEquals(account, StpUtil.getLoginIdByToken(shortGameToken), "刚签发的短 TTL game token 应有效");
        assertTrue(StpUtil.getTokenTimeout(shortGameToken) <= 1L);

        Thread.sleep(1_400L);

        // 绝对过期：/GameProfile 走的 getLoginIdByToken 返回 null（过期），而不是返回账号
        assertNull(StpUtil.getLoginIdByToken(shortGameToken), "超过 timeout 后 game token 必须失效");
        assertEquals(-2L, StpUtil.getTokenTimeout(shortGameToken), "过期后 token 映射应不存在");
        // 网页 token 不受 game 短 TTL 影响
        assertEquals(account, StpUtil.getLoginIdByToken(pcToken), "web_pc（全局 30 天）不得被 game 短 TTL 波及");
        assertTrue(StpUtil.getTokenTimeout(pcToken) > GLOBAL_WEB_TIMEOUT - 30L);
    }

    @Test
    void shortActiveTimeoutFreezesIdleGameTokenButWebTokenSurvives() throws InterruptedException {
        String account = "ttl-short-idle";

        StpUtil.login(account, LoginDevice.WEB_MOBILE.getKey());
        String mobileToken = StpUtil.getTokenValue();

        // 绝对有效期 30s（未到），闲置窗口 1s
        StpUtil.login(account, GameATokenPolicy.loginParameter(30, 1));
        String shortGameToken = StpUtil.getTokenValue();
        assertNear("短闲置窗口生效值", 1L, StpUtil.getStpLogic().getTokenActiveTimeoutByToken(shortGameToken));
        assertEquals(account, StpUtil.getLoginIdByToken(shortGameToken));

        // activeTimeout=1s 时 Sa-Token 以整数秒差计算，需要 >1s 才判冻结；留足余量
        Thread.sleep(2_300L);

        // 闲置冻结：getLoginIdByToken（/GameProfile 路径）返回 null；token 仍在绝对有效期内
        assertNull(StpUtil.getLoginIdByToken(shortGameToken), "超过 active-timeout 后闲置 game token 必须被冻结");
        assertEquals(-2L, StpUtil.getStpLogic().getTokenActiveTimeoutByToken(shortGameToken), "应已被冻结");
        assertTrue(StpUtil.getTokenTimeout(shortGameToken) > 0L, "冻结不等于绝对过期：token 映射仍有剩余 TTL");
        // 网页 token 仍有效（闲置窗口仍是全局 2 天）
        assertEquals(account, StpUtil.getLoginIdByToken(mobileToken), "web_mobile 不得被 game 闲置窗口波及");
    }

    @Test
    void activeTimeoutOverrideIsIgnoredUnlessDynamicActiveTimeoutIsEnabled() throws InterruptedException {
        String accountNoDynamic = "ttl-switch-off";
        String accountDynamic = "ttl-switch-on";

        // 对照：dynamic-active-timeout=false 时 Sa-Token 1.46 忽略 per-token activeTimeout，回退全局 172800s
        SaManager.getConfig().setDynamicActiveTimeout(false);
        StpUtil.login(accountNoDynamic, GameATokenPolicy.loginParameter(30, 1));
        String ignoredToken = StpUtil.getTokenValue();
        assertNear("未开 dynamic 时 activeTimeout 回退全局 172800", GLOBAL_WEB_ACTIVE_TIMEOUT,
                StpUtil.getStpLogic().getTokenActiveTimeoutByToken(ignoredToken));
        assertEquals(accountNoDynamic, StpUtil.getLoginIdByToken(ignoredToken));

        // 开启后（生产 app.yml 配置）：同一个 helper 传入的 1s 闲置窗口真正生效
        SaManager.getConfig().setDynamicActiveTimeout(true);
        StpUtil.login(accountDynamic, GameATokenPolicy.loginParameter(30, 1));
        String effectiveToken = StpUtil.getTokenValue();
        assertNear("开启 dynamic 后 activeTimeout=1 生效", 1L,
                StpUtil.getStpLogic().getTokenActiveTimeoutByToken(effectiveToken));
        assertNotEquals(ignoredToken, effectiveToken);

        Thread.sleep(2_300L);

        // 开启后签发的 token 已冻结；未开 dynamic 时签发的对照 token 仍有效（因回退 172800s）
        assertNull(StpUtil.getLoginIdByToken(effectiveToken), "开启动态 activeTimeout 后短闲置窗口应冻结 token");
        assertEquals(accountNoDynamic, StpUtil.getLoginIdByToken(ignoredToken),
                "未开 dynamic 时传入的 activeTimeout 被忽略（回退全局），不应在 2.3s 后失效");
        assertFalse(StpUtil.getStpLogic().isFreeze(ignoredToken));
    }

    private static void assertNear(String what, long expected, long actual) {
        assertTrue(actual <= expected && actual > expected - 30L,
                what + " 期望≈" + expected + "，实际=" + actual);
    }
}
