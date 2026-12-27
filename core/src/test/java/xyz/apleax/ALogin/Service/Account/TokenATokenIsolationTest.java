package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.context.SaHolder;
import cn.dev33.satoken.context.mock.SaRequestForMock;
import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.temp.SaTempUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.LoginDevice;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01 §2.4：Token（SaTempUtil 临时令牌，进服链接用，5 分钟/用后删/断开清理）与
 * AToken（StpUtil 登录会话，web_pc/web_mobile/game 键）禁止混用。
 * <p>
 * 用真实 Sa-Token 1.46（mock context + 默认内存 DAO）验证：
 * <ul>
 *     <li>AToken（web 键或 game 键）交给 {@code SaTempUtil.parseToken} 必然解析失败 →
 *         {@code /Login?token=<AToken>} 不会被判成 game、Confirm/LoginCode 返回 401004；</li>
 *     <li>临时 Token 在 {@code StpUtil} 维度不是登录会话：{@code getLoginIdByToken}/{@code getTokenTimeout} 无效，
 *         作为 AToken 请求头时 {@code isLogin()=false}、{@code checkLogin()} 抛 NotLoginException（拦截器渲染 401001）；</li>
 *     <li>临时 Token 被使用/断开清理（SaTempUtil.deleteToken，生产调用点 LoginEventListener / PlayerDisconnectEventListener）
 *         后无法再解析；TTL 为 5 分钟量级。</li>
 * </ul>
 */
class TokenATokenIsolationTest {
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
        cfg.setIsConcurrent(false).setIsShare(false)
                .setTimeout(2_592_000L).setActiveTimeout(172_800L)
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

    @Test
    void atokenCannotBeConsumedAsTempToken() {
        // 网页键 AToken
        StpUtil.login("iso-web-1", LoginDevice.WEB_PC.getKey());
        String webAtoken = StpUtil.getTokenValue();
        assertNotNull(webAtoken);
        assertNull(SaTempUtil.parseToken(webAtoken), "网页 AToken 不是临时 Token，SaTempUtil 必须解析失败");
        assertNull(SaTempUtil.parseToken(webAtoken, UUID.class));

        // game 键 AToken（/l、Login?token=<Token>、正版自动登录、基岩自动登录签发）同样不是临时 Token
        GameATokenPolicy.login("iso-game-1");
        String gameAtoken = StpUtil.getTokenValue();
        assertNotNull(gameAtoken);
        assertNull(SaTempUtil.parseToken(gameAtoken), "game 键 AToken 不是临时 Token，不能被 Confirm/Login 当临时凭证消费");
        assertNull(SaTempUtil.parseToken(gameAtoken, UUID.class));
        // 对照：AToken 作为 StpUtil 会话本身有效（只是不能被 SaTempUtil 接受）
        assertEquals("iso-game-1", StpUtil.getLoginIdByToken(gameAtoken));
    }

    @Test
    void tempTokenIsNotAnAtoken() {
        UUID player = UUID.randomUUID();
        String temp = SaTempUtil.createToken(player, 300, true);
        assertNotNull(temp);

        // 临时 Token 解析出自己的临时玩家 UUID，TTL 为 5 分钟量级
        assertEquals(player, SaTempUtil.parseToken(temp, UUID.class));
        long remaining = SaTempUtil.getTimeout(temp);
        assertTrue(remaining > 290 && remaining <= 300, "临时 Token 应为 5 分钟 TTL，实际剩余=" + remaining);

        // 临时 Token 不是 Sa-Token 登录会话：不能按 AToken 查出登录账号/有效期
        assertNull(StpUtil.getLoginIdByToken(temp), "临时 Token 不是 AToken，getLoginIdByToken 必须返回 null");
        assertEquals(-2L, StpUtil.getTokenTimeout(temp), "临时 Token 没有 AToken 的 token→loginId 映射");

        // 把临时 Token 当 AToken 放在请求头：不构成登录态，checkLogin 抛 NotLoginException（→ 拦截器 401001）
        ((SaRequestForMock) SaHolder.getRequest()).headerMap.put("AToken", temp);
        assertFalse(StpUtil.isLogin(), "携带临时 Token 的请求不得被视为已登录");
        assertThrows(NotLoginException.class, StpUtil::checkLogin, "临时 Token 不能通过 AToken 登录校验");
        // 同一请求即使同时带有效的临时 Token 参数，也不能绕过 AToken 校验
        assertFalse(StpUtil.isLogin());
    }

    @Test
    void tempTokenIsInvalidAfterUseOrDisconnectCleanup() {
        UUID player = UUID.randomUUID();
        String temp = SaTempUtil.createToken(player, 300, true);
        assertEquals(player, SaTempUtil.parseToken(temp, UUID.class));
        assertTrue(SaTempUtil.getTempTokenList(player).contains(temp));

        // LoginEventListener 确认成功用后删 / PlayerDisconnectEventListener 玩家断开时清理：同一删除语义
        SaTempUtil.deleteToken(temp);

        assertNull(SaTempUtil.parseToken(temp, UUID.class), "用后/断开清理的临时 Token 不得再被解析");
        assertNull(SaTempUtil.parseToken(temp));
        assertTrue(SaTempUtil.getTempTokenList(player).isEmpty(), "临时 Token 索引应随删除清理");
    }

    @Test
    void tempTokenValueIsBoundToItsOwnPlayer() {
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();
        String tempA = SaTempUtil.createToken(playerA, 300, true);
        assertEquals(playerA, SaTempUtil.parseToken(tempA, UUID.class));
        // 解析结果只属于签发时的临时玩家，不会变成另一个玩家或登录账号
        assertFalse(playerB.equals(SaTempUtil.parseToken(tempA, UUID.class)));
        assertNull(StpUtil.getLoginIdByToken(tempA));
    }
}
