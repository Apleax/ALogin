package xyz.apleax.ALogin.Config;

import cn.dev33.satoken.context.SaHolder;
import cn.dev33.satoken.context.model.SaRequest;
import cn.dev33.satoken.router.SaRouter;
import cn.dev33.satoken.solon.integration.SaTokenInterceptor;
import cn.dev33.satoken.stp.StpUtil;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Configuration;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.Service.Permission.PermissionService;

import java.util.Locale;

/**
 * Sa-Token 路由过滤器配置
 */
@Slf4j
@Configuration
public record SaTokenInterceptorConfig() implements LifecycleBean {

    @Override
    public void start() {
        log.info("SaToken Loading Complete");
    }

    @Managed(index = -100)  //-100，是顺序位（低值优先）
    public SaTokenInterceptor saTokenInterceptor(PermissionService permissionService) {
        log.info("SaToken Loading...");
        return new SaTokenInterceptor()
                // 指定 [拦截路由]
                .addInclude("/**")
                // 认证函数: 每次请求执行（登录校验 + 可配置的接口权限鉴定）
                .setAuth(_ -> {
                    SaRouter.match("/**", StpUtil::checkLogin);
                    // B5 DES-01 B：登录校验之后、权限鉴定之前做网页 API 设备白名单
                    checkWebApiDevice();
                    checkApiPermission(permissionService);
                })
                // 前置函数：在每次认证函数之前执行
                .setBeforeAuth(_ -> {
                    // ---------- 设置一些安全响应头 ----------
                    SaHolder.getResponse()
                            // 服务器名称
                            .setServer(Solon.cfg().appName())
                            // 是否可以在iframe显示视图： DENY=不可以 | SAMEORIGIN=同域下可以 | ALLOW-FROM uri=指定域名下可以
                            .setHeader("X-Frame-Options", "DENY")
                            // 是否启用浏览器默认XSS防护： 0=禁用 | 1=启用 | 1; mode=blo1ck 启用, 并在检查到XSS攻击时，停止渲染页面
                            .setHeader("X-XSS-Protection", "1; mode=block")
                            // 禁用浏览器内容嗅探
                            .setHeader("X-Content-Type-Options", "nosniff");
                });
    }

    /**
     * B5 DES-01 B：网页 API 设备白名单。
     * <p>
     * 对需要登录的 {@code /api/web/**} 路由（非 {@code @SaIgnore}），在 {@code StpUtil.checkLogin()} 之后要求
     * 当前 AToken 的登录设备键为 {@code web_pc} 或 {@code web_mobile}；{@code game} 键 AToken 抛
     * {@link ErrorCode#PERMISSION_DENIED}（HTTP 200 + 业务码 403001，由 AppFitter 统一渲染信封）。
     * <ul>
     *     <li>{@code @SaIgnore} 方法由 {@code SaTokenInterceptor} 在注解阶段直接跳过整个 auth 回调，
     *         因此 {@code /api/web/user/GameProfile}（web+game 均可用）与 Login/Register 等公共接口天然不受影响；</li>
     *     <li>未登录请求先由 {@code StpUtil.checkLogin()} 以 401001 拒绝；</li>
     *     <li>检查发生在任何 Controller/Service 之前，拒绝时不会产生登出、缓存刷新、事件投递或临时 token 消费；</li>
     *     <li>作用域仅 {@code /api/web/**}：其它非 web 路由按既有鉴权逻辑处理，不在此白名单范围内。</li>
     * </ul>
     */
    private static void checkWebApiDevice() {
        SaRequest request = SaHolder.getRequest();
        if (request == null) return;
        checkWebApiDevice(request.getRequestPath(), StpUtil.getLoginDeviceType());
    }

    /**
     * 设备白名单判定纯函数（包级可见供单测）：仅 {@code /api/web/**} 需要检查；设备键仅放行
     * {@code web_pc}/{@code web_mobile}，其余（game、null、未知键或旧键）一律 fail-closed 抛 403001。
     */
    static void checkWebApiDevice(String requestPath, String loginDeviceType) {
        if (!isWebApiPath(requestPath)) return;
        if (!LoginDevice.isWebKey(loginDeviceType)) {
            throw ApiException.of(ErrorCode.PERMISSION_DENIED);
        }
    }

    /**
     * 是否属于网页 API 作用域（前缀匹配，大小写不敏感以 fail-closed 覆盖容器可能的路由归一化）。
     */
    static boolean isWebApiPath(String requestPath) {
        if (requestPath == null) return false;
        String normalized = requestPath.toLowerCase(Locale.ROOT);
        return normalized.equals("/api/web") || normalized.startsWith("/api/web/");
    }

    /**
     * 接口级权限鉴定：命中 permission.yml 中配置的规则时校验权限节点与/或权限组；未命中的接口不做校验
     * <p>
     * 同一请求可能命中多条规则，**全部生效**（逻辑与），避免宽规则把严规则静默覆盖。
     * 鉴定失败（LuckPerms 不可达等）默认 fail-closed，会由 {@link PermissionService} 返回空权限集合而拒绝访问。
     */
    private static void checkApiPermission(PermissionService permissionService) {
        if (!permissionService.enabled()) return;
        SaRequest request = SaHolder.getRequest();
        if (request == null) return;
        for (PermissionProperties.Api.Rule rule : permissionService.matchApiRules(request.getRequestPath(), request.getMethod())) {
            if (rule.permission() != null && !rule.permission().isBlank()) StpUtil.checkPermission(rule.permission());
            // Sa-Token 的权限组校验方法固定叫 checkRole，这里承载的就是"权限组"语义
            if (rule.group() != null && !rule.group().isBlank()) StpUtil.checkRole(rule.group());
        }
    }
}
