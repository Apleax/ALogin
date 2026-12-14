package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * ApiException 五个静态工厂的文案/数据/cause 语义
 */
class ApiExceptionTest {

    @Test
    void ofUsesCodeMessageByDefault() {
        assertEquals(ErrorCode.NOT_LOGIN.message(),
                ApiException.of(ErrorCode.NOT_LOGIN).description());
    }

    @Test
    void ofFormatsStringTemplateArg() {
        assertEquals("邮箱或密码错误",
                ApiException.of(ErrorCode.CREDENTIAL_MISMATCH, "邮箱").description());
    }

    @Test
    void ofFormatsIntegerTemplateArg() {
        assertEquals("7日后可以再次使用该昵称",
                ApiException.of(ErrorCode.NICKNAME_REUSE_COOLDOWN, 7L).description());
    }

    @Test
    void withDataCarriesPayload() {
        ApiException e = ApiException.withData(ErrorCode.VERIFY_CODE_FREQUENT, 42L);
        assertEquals(42L, e.data());
        assertEquals("获取失败", e.description());
    }

    @Test
    void rawKeepsDescriptionVerbatim() {
        assertEquals("字段 x 非法",
                ApiException.raw(ErrorCode.PARAM_INVALID, "字段 x 非法").description());
    }

    @Test
    void causedByKeepsOriginalCause() {
        Throwable cause = new IllegalStateException("boom");
        assertSame(cause, ApiException.causedBy(ErrorCode.INTERNAL_ERROR, cause).getCause());
    }

    @Test
    void withDataFormatsTemplateArgs() {
        ApiException e = ApiException.withData(ErrorCode.LOGIN_LOCKED,
                Map.of("retryAfterSeconds", 600), 10);
        assertEquals(ErrorCode.LOGIN_LOCKED, e.errorCode());
        assertEquals("账号已锁定，请 10 分钟后重试", e.description(), "有 args 时必须按文案模板格式化");
        assertEquals(Map.of("retryAfterSeconds", 600), e.data(), "data 必须原样透传");
    }

    @Test
    void withDataFormatsPercentDForIpThrottled() {
        ApiException e = ApiException.withData(ErrorCode.LOGIN_IP_THROTTLED,
                Map.of("retryAfterSeconds", 300), 5);
        assertEquals("操作过于频繁，请 5 分钟后重试", e.description());
    }

    @Test
    void withDataWithoutArgsKeepsLegacyBehavior() {
        Object data = Map.of("resetRequired", true);
        // 两参调用必须继续绑定旧重载：不格式化、文案即码文案
        ApiException e = ApiException.withData(ErrorCode.PEPPER_VERSION_EXPIRED, data);
        assertEquals(ErrorCode.PEPPER_VERSION_EXPIRED.message(), e.description());
        assertSame(data, e.data());
    }

    @Test
    void withDataWithEmptyArgsKeepsLegacyBehavior() {
        ApiException e = ApiException.withData(ErrorCode.LOGIN_BUSY, 42L, new Object[0]);
        assertEquals(ErrorCode.LOGIN_BUSY.message(), e.description(), "无参数时不得走 String.format");
        assertEquals(42L, e.data());
    }

    @Test
    void newLoginErrorCodesCarryExpectedMessages() {
        assertEquals(401012, ErrorCode.LOGIN_CHALLENGE_REQUIRED.code());
        assertEquals("请输入邮箱验证码", ErrorCode.LOGIN_CHALLENGE_REQUIRED.message());
        assertEquals(429002, ErrorCode.LOGIN_LOCKED.code());
        assertEquals(429003, ErrorCode.LOGIN_IP_THROTTLED.code());
        assertEquals(429004, ErrorCode.LOGIN_BUSY.code());
        assertEquals(401014, ErrorCode.PEPPER_VERSION_EXPIRED.code());
        assertEquals(200, ErrorCode.LOGIN_CHALLENGE_REQUIRED.httpStatus(), "业务失败仍返回 HTTP 200");
    }
}
