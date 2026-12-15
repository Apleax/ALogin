package xyz.apleax.ALogin.Config;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01 B：网页 API 设备白名单判定（{@link SaTokenInterceptorConfig#checkWebApiDevice(String, String)}）。
 * <p>
 * 白名单实际挂在 Sa-Token 拦截器 {@code setAuth} 中：{@code @SaIgnore} 方法由框架在注解阶段跳过整个 auth 回调
 * （所以 GameProfile/Login 等公共接口天然不进本检查），未登录先被 {@code StpUtil.checkLogin()} 以 401001 拒绝，
 * 通过登录校验后本函数对全部需登录的 {@code /api/web/**} 路由只放行 web_pc/web_mobile 键的 AToken，
 * 其余一律抛 {@link ErrorCode#PERMISSION_DENIED}（403001，HTTP 200，由 AppFitter 渲染统一信封）。
 */
class SaTokenInterceptorConfigTest {
    /**
     * B5-0 审计 §3.2 列出的全部 18 个需登录 /api/web/** 端点（含 Logout/RefreshCache/Confirm 等有副作用接口）。
     */
    private static final List<String> LOGIN_REQUIRED_WEB_ENDPOINTS = List.of(
            "/api/web/account/Logout",
            "/api/web/account/RefreshCache",
            "/api/web/account/GameLogin/Confirm",
            "/api/web/user/GetUserInfo",
            "/api/web/user/Config",
            "/api/web/user/SkinStatus",
            "/api/web/user/AutoLogin",
            "/api/web/user/UploadSkin",
            "/api/web/user/SkinLibrary",
            "/api/web/user/SkinLibrary/Use",
            "/api/web/user/SkinAvatar",
            "/api/web/user/SkinDownload",
            "/api/web/user/ChangeNickName",
            "/api/web/premium/BindCode",
            "/api/web/premium/Unbind",
            "/api/web/permission/Nodes",
            "/api/web/server/List");

    @Test
    void allLoginRequiredWebEndpointsRejectGameTokenWith403001() {
        for (String path : LOGIN_REQUIRED_WEB_ENDPOINTS) {
            ApiException e = assertThrows(ApiException.class,
                    () -> SaTokenInterceptorConfig.checkWebApiDevice(path, "game"),
                    "game 键 AToken 必须被拒绝: " + path);
            assertEquals(ErrorCode.PERMISSION_DENIED, e.errorCode(), "业务码必须为 403001: " + path);
            assertEquals(403001, e.errorCode().code());
            assertEquals(200, e.errorCode().httpStatus(), "403001 按项目约定为 HTTP 200 + 信封");
            assertEquals("你没有这个权限", e.description());
        }
    }

    @Test
    void webPcAndWebMobileTokensPassAllWebEndpoints() {
        for (String path : LOGIN_REQUIRED_WEB_ENDPOINTS) {
            SaTokenInterceptorConfig.checkWebApiDevice(path, "web_pc");
            SaTokenInterceptorConfig.checkWebApiDevice(path, "web_mobile");
        }
    }

    @Test
    void unknownNullOrLegacyDeviceKeysFailClosedOnWebPaths() {
        for (String bad : new String[]{null, "", "web", "bedrock", "WEB_PC", "unknown", "admin"}) {
            ApiException e = assertThrows(ApiException.class,
                    () -> SaTokenInterceptorConfig.checkWebApiDevice("/api/web/user/GetUserInfo", bad),
                    "未知/旧设备键必须 fail-closed: " + bad);
            assertEquals(ErrorCode.PERMISSION_DENIED, e.errorCode());
        }
    }

    @Test
    void webApiScopeMatchesPrefixCaseInsensitively() {
        assertTrue(SaTokenInterceptorConfig.isWebApiPath("/api/web/user/GetUserInfo"));
        assertTrue(SaTokenInterceptorConfig.isWebApiPath("/api/web/account/Logout"));
        assertTrue(SaTokenInterceptorConfig.isWebApiPath("/api/web"));
        assertTrue(SaTokenInterceptorConfig.isWebApiPath("/api/web/"));
        assertTrue(SaTokenInterceptorConfig.isWebApiPath("/API/WEB/user/GetUserInfo"), "大写路径归一化后仍受保护（fail-closed）");
        assertFalse(SaTokenInterceptorConfig.isWebApiPath(null));
        assertFalse(SaTokenInterceptorConfig.isWebApiPath(""));
        assertFalse(SaTokenInterceptorConfig.isWebApiPath("/api/internal/bedrock/Bind"));
        assertFalse(SaTokenInterceptorConfig.isWebApiPath("/api/internal/premium/BoundUuids"));
        assertFalse(SaTokenInterceptorConfig.isWebApiPath("/api/webb/user/GetUserInfo"), "前缀必须是 /api/web/ 边界");
        assertFalse(SaTokenInterceptorConfig.isWebApiPath("/ws/agent"));
        assertFalse(SaTokenInterceptorConfig.isWebApiPath("/"));
    }

    @Test
    void nonWebRoutesAreNotAffectedByWebDeviceWhitelist() {
        // 非 /api/web/** 路由保持原鉴权逻辑：白名单不在此处拦截（内部接口自己的共享密钥校验不变）
        SaTokenInterceptorConfig.checkWebApiDevice("/api/internal/bedrock/Bind", "game");
        SaTokenInterceptorConfig.checkWebApiDevice("/api/internal/bedrock/Handoff", "game");
        SaTokenInterceptorConfig.checkWebApiDevice("/api/internal/premium/BoundUuids", null);
        SaTokenInterceptorConfig.checkWebApiDevice("/ws/agent", null);
        SaTokenInterceptorConfig.checkWebApiDevice("/api/webb/user/GetUserInfo", "game");
    }
}
