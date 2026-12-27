package xyz.apleax.ALogin.Enum;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * B5 DES-01：登录设备三键（{@code web_pc}/{@code web_mobile}/{@code game}）的顶号契约。
 * <p>
 * {@code is-concurrent=false} 时只顶掉同 device 键的旧会话，不同键互不影响：
 * <ul>
 *     <li>PC 网页（web_pc）与移动网页（web_mobile）互不顶；同键互顶；</li>
 *     <li>game 键同时承载 Java 与基岩（原 bedrock 键已合并）：Java 登录与基岩登录同键互顶；</li>
 *     <li>web_pc/web_mobile 与 game 三键之间互不顶。</li>
 * </ul>
 * 用真实 Sa-Token 1.46 的 mock context + 默认内存 DAO 验证框架层行为。
 */
class LoginDeviceConcurrencyTest {
    private Boolean originalConcurrent;
    private Boolean originalShare;
    private long originalTimeout;
    private long originalActiveTimeout;
    private Boolean originalAutoRenew;

    @BeforeEach
    void setUp() {
        SaTokenConfig cfg = SaManager.getConfig();
        originalConcurrent = cfg.getIsConcurrent();
        originalShare = cfg.getIsShare();
        originalTimeout = cfg.getTimeout();
        originalActiveTimeout = cfg.getActiveTimeout();
        originalAutoRenew = cfg.getAutoRenew();
        cfg.setIsConcurrent(false).setIsShare(false).setTimeout(2592000).setActiveTimeout(172800).setAutoRenew(true);
        SaTokenContextMockUtil.setMockContext();
    }

    @AfterEach
    void tearDown() {
        SaTokenConfig cfg = SaManager.getConfig();
        cfg.setIsConcurrent(originalConcurrent).setIsShare(originalShare)
                .setTimeout(originalTimeout).setActiveTimeout(originalActiveTimeout).setAutoRenew(originalAutoRenew);
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void sameWebPcLoginReplacesOldWebPcOnly() {
        StpUtil.login("10000001", LoginDevice.WEB_PC.getKey());
        String firstPc = StpUtil.getTokenValue();
        assertNotNull(firstPc);

        StpUtil.login("10000001", LoginDevice.WEB_PC.getKey());
        String secondPc = StpUtil.getTokenValue();
        assertNotNull(secondPc);

        // 同键：新登录顶掉旧会话（旧 token 失效）
        assertNull(StpUtil.getLoginIdByToken(firstPc));
        assertEquals("10000001", StpUtil.getLoginIdByToken(secondPc));
        assertEquals(LoginDevice.WEB_PC.getKey(), StpUtil.getLoginDeviceTypeByToken(secondPc));

        // 移动端网页是另一个键：登录它不会顶掉 PC 会话
        StpUtil.login("10000001", LoginDevice.WEB_MOBILE.getKey());
        String mobile = StpUtil.getTokenValue();
        assertEquals("10000001", StpUtil.getLoginIdByToken(secondPc), "web_mobile 登录不得顶掉 web_pc");
        assertEquals("10000001", StpUtil.getLoginIdByToken(mobile));
        assertEquals(LoginDevice.WEB_MOBILE.getKey(), StpUtil.getLoginDeviceTypeByToken(mobile));

        // 同 web_mobile 再登录只顶掉旧移动端
        StpUtil.login("10000001", LoginDevice.WEB_MOBILE.getKey());
        String secondMobile = StpUtil.getTokenValue();
        assertNull(StpUtil.getLoginIdByToken(mobile));
        assertEquals("10000001", StpUtil.getLoginIdByToken(secondPc), "web_mobile 互顶不得影响 web_pc");
        assertEquals("10000001", StpUtil.getLoginIdByToken(secondMobile));
    }

    @Test
    void threeDeviceKeysCoexistAndSameKeyReplacesOnlyItself() {
        StpUtil.login("10000002", LoginDevice.WEB_PC.getKey());
        String pcToken = StpUtil.getTokenValue();

        StpUtil.login("10000002", LoginDevice.WEB_MOBILE.getKey());
        String mobileToken = StpUtil.getTokenValue();

        StpUtil.login("10000002", LoginDevice.GAME.getKey());
        String gameToken = StpUtil.getTokenValue();

        // 三个键：各自独立在线
        assertEquals("10000002", StpUtil.getLoginIdByToken(pcToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(mobileToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(gameToken));
        assertEquals(3, StpUtil.getTokenValueListByLoginId("10000002").size());
        assertEquals(LoginDevice.WEB_PC.getKey(), StpUtil.getLoginDeviceTypeByToken(pcToken));
        assertEquals(LoginDevice.WEB_MOBILE.getKey(), StpUtil.getLoginDeviceTypeByToken(mobileToken));
        assertEquals(LoginDevice.GAME.getKey(), StpUtil.getLoginDeviceTypeByToken(gameToken));

        // game 再次登录只顶掉旧 game
        StpUtil.login("10000002", LoginDevice.GAME.getKey());
        String newGameToken = StpUtil.getTokenValue();
        assertEquals("10000002", StpUtil.getLoginIdByToken(pcToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(mobileToken));
        assertNull(StpUtil.getLoginIdByToken(gameToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(newGameToken));

        // web_mobile 再登录只顶掉旧 mobile
        StpUtil.login("10000002", LoginDevice.WEB_MOBILE.getKey());
        String newMobileToken = StpUtil.getTokenValue();
        assertEquals("10000002", StpUtil.getLoginIdByToken(pcToken));
        assertNull(StpUtil.getLoginIdByToken(mobileToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(newGameToken));
        assertEquals("10000002", StpUtil.getLoginIdByToken(newMobileToken));
    }

    @Test
    void javaAndBedrockShareGameKeySoNewGameLoginReplacesOld() {
        // Java 登录（/l、正版、Login?token=<Token>）与基岩登录（免密、表单密码）都签发 game 键
        StpUtil.login("10000004", LoginDevice.GAME.getKey());
        String javaToken = StpUtil.getTokenValue();
        assertNotNull(javaToken);

        // 基岩端使用同一个 game 键登录 → 顶掉 Java 端（Java 与基岩不能同时进游戏）
        StpUtil.login("10000004", LoginDevice.GAME.getKey());
        String bedrockToken = StpUtil.getTokenValue();
        assertNotNull(bedrockToken);

        assertNull(StpUtil.getLoginIdByToken(javaToken), "同 game 键：基岩新登录必须顶掉旧 Java 会话");
        assertEquals("10000004", StpUtil.getLoginIdByToken(bedrockToken));
        assertEquals(LoginDevice.GAME.getKey(), StpUtil.getLoginDeviceTypeByToken(bedrockToken));
        assertEquals(1, StpUtil.getTokenValueListByLoginId("10000004").size(), "Java/基岩共用一个 game 键，只应留一个会话");
    }

    @Test
    void noDeviceLookupReturnsLastTokenAndDeviceLookupIsExact() {
        StpUtil.login("10000003", LoginDevice.WEB_PC.getKey());
        String pcToken = StpUtil.getTokenValue();
        StpUtil.login("10000003", LoginDevice.GAME.getKey());
        String gameToken = StpUtil.getTokenValue();
        StpUtil.login("10000003", LoginDevice.WEB_MOBILE.getKey());
        String mobileToken = StpUtil.getTokenValue();

        // 不带 device 的查询取"队列最后一个"（跨设备不筛选）——所以进服 cookie 不能靠它反查
        assertEquals(mobileToken, StpUtil.getTokenValueByLoginId("10000003"));

        // 带上 device 键才能精确取到目标终端的 token
        assertEquals(pcToken, StpUtil.getTokenValueByLoginId("10000003", LoginDevice.WEB_PC.getKey()));
        assertEquals(mobileToken, StpUtil.getTokenValueByLoginId("10000003", LoginDevice.WEB_MOBILE.getKey()));
        assertEquals(gameToken, StpUtil.getTokenValueByLoginId("10000003", LoginDevice.GAME.getKey()));
    }
}
