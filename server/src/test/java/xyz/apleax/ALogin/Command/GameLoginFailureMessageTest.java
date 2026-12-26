package xyz.apleax.ALogin.Command;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * T8：游戏端（{@code /l}）失败文案与 429002 分钟取整（规格 §3.2）
 * <p>
 * 黑盒无法覆盖游戏内指令（需要真实 Minestom Player + MC 客户端），因此用
 * {@link LoginCommand#gameFailureMessage(ErrorCode, Object)} 这个纯函数直接断言文案。
 * <p>
 * 断言一律使用<b>字面量</b>而不复用生产常量拼接：文案是玩家可见的验收对象，字面量才能锁住
 * "实际输出是什么"，而不是"输出等于自己"。
 *
 * @author Apleax
 */
class GameLoginFailureMessageTest {

    @Test
    void challengeRequiredMessage() {
        Object data = Map.of("email", "a***@b.com", "retryAfterSeconds", 60L, "codeSent", true);
        assertEquals("该账号需要在网页完成验证后再登录",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_CHALLENGE_REQUIRED, data));
    }

    @Test
    void lockedFrom600SecondsIsTenMinutes() {
        Object data = Map.of("email", "a***@b.com", "retryAfterSeconds", 600L);
        assertEquals("账号已锁定，请 10 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, data));
    }

    @Test
    void lockedFromOneSecondRoundsUpToOneMinute() {
        // 1 秒也必须显示 1 分钟，不能出现「0 分钟后重试」
        Object data = Map.of("retryAfterSeconds", 1L);
        assertEquals("账号已锁定，请 1 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, data));
    }

    @Test
    void lockedFrom61SecondsRoundsUpToTwoMinutes() {
        Object data = Map.of("retryAfterSeconds", 61L);
        assertEquals("账号已锁定，请 2 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, data));
    }

    @Test
    void lockedAcceptsBoxedIntegerPayload() {
        Object data = Map.of("retryAfterSeconds", 61);
        assertEquals("账号已锁定，请 2 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, data));
    }

    @Test
    void ipThrottledMessage() {
        Object data = Map.of("retryAfterSeconds", 300L);
        assertEquals("登录请求过多，请稍后再试",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_IP_THROTTLED, data));
    }

    @Test
    void loginBusyMessage() {
        Object data = Map.of("retryAfterSeconds", 5L);
        assertEquals("登录请求过多，请稍后再试",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_BUSY, data));
    }

    @Test
    void pepperVersionExpiredMessage() {
        Object data = Map.of("resetRequired", true);
        assertEquals("你已长时间未登录，请先到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.PEPPER_VERSION_EXPIRED, data));
    }

    @Test
    void credentialMismatchMessage() {
        assertEquals("邮箱或密码错误",
                LoginCommand.gameFailureMessage(ErrorCode.CREDENTIAL_MISMATCH, null));
    }

    @Test
    void unknownEmailBranchUsesExactlyTheSameTextAsWrongPassword() {
        // B3-2：游戏 /l 的"未知邮箱"与"已知账号错密码"两个分支必须逐字一致（"邮箱不存在"不得再出现）
        assertEquals("邮箱或密码错误", LoginCommand.credentialMismatchMessage());
        assertEquals(LoginCommand.gameFailureMessage(ErrorCode.CREDENTIAL_MISMATCH, null),
                LoginCommand.credentialMismatchMessage());
    }

    @Test
    void lockedWithNullDataFallsBackToOneMinute() {
        assertEquals("账号已锁定，请 1 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, null));
    }

    @Test
    void lockedWithNonMapDataFallsBackToOneMinute() {
        assertEquals("账号已锁定，请 1 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, "not-a-map"));
    }

    @Test
    void lockedWithMapMissingRetryAfterSecondsFallsBackToOneMinute() {
        assertEquals("账号已锁定，请 1 分钟后重试，或到网页重置密码",
                LoginCommand.gameFailureMessage(ErrorCode.LOGIN_LOCKED, Map.of("email", "a***@b.com")));
    }

    @Test
    void unrecognizedCodeReturnsNull() {
        // sendApiFailure 依赖 null 判定"未识别 → 交给外层兜底"，不能被悄悄改成通用文案
        assertNull(LoginCommand.gameFailureMessage(ErrorCode.INTERNAL_ERROR, null));
    }

    @Test
    void twoFactorFailureMessagesUseApprovedText() {
        assertEquals("动态令牌错误或已失效",
                LoginCommand.gameFailureMessage(ErrorCode.TWO_FACTOR_INVALID, null));
        assertEquals("动态令牌尝试过多，请 1 分钟后重试",
                LoginCommand.gameFailureMessage(ErrorCode.TWO_FACTOR_THROTTLED, Map.of("retryAfterSeconds", 1L)));
        assertEquals("动态令牌尝试过多，请 2 分钟后重试",
                LoginCommand.gameFailureMessage(ErrorCode.TWO_FACTOR_THROTTLED, Map.of("retryAfterSeconds", 61)));
        assertEquals("双因素验证服务暂不可用，请稍后重试",
                LoginCommand.gameFailureMessage(ErrorCode.TWO_FACTOR_UNAVAILABLE, null));
    }

    @Test
    void twoFactorGameInstructionsMatchApprovedCopy() {
        assertEquals("用法: /l <邮箱> <密码>；开启双因素认证后还需输入 /l code <6位动态码>", LoginCommand.USAGE);
        assertEquals("密码验证成功，请输入 /l code <6位动态码>", LoginCommand.TWO_FACTOR_PROMPT);
        assertEquals("验证已过期，请重新输入邮箱和密码登录", LoginCommand.TWO_FACTOR_EXPIRED);
    }
}
