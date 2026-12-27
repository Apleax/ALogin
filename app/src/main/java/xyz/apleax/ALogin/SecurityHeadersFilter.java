package xyz.apleax.ALogin;

import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.Filter;
import org.noear.solon.core.handle.FilterChain;

/**
 * B4-3：全局安全响应头过滤器。
 * <p>
 * 以比 AppFitter / 鉴权拦截器更低的 index 注册（最外层），保证 200/400/401/404/405、OPTIONS 预检
 * 以及 AppFitter 渲染的错误响应都携带同样的头（AppFitter 在内部渲染时这些头已经写在响应上）。
 * <p>
 * 头清单：
 * <ul>
 *     <li>{@code X-Frame-Options: DENY}、{@code X-XSS-Protection: 1; mode=block}、
 *     {@code X-Content-Type-Options: nosniff}（沿用原 SaTokenInterceptor 配置）</li>
 *     <li>{@code Referrer-Policy: strict-origin-when-cross-origin}</li>
 *     <li>{@code Permissions-Policy: geolocation=(), microphone=(), camera=()}</li>
 *     <li>{@code Content-Security-Policy: default-src 'none'; frame-ancestors 'none'}
 *     （纯 API JSON/图片响应，不承载 HTML 页面）</li>
 *     <li>{@code Strict-Transport-Security: max-age=31536000; includeSubDomains}：
 *     <b>仅</b>当 {@code Security.headers.hsts-enabled: true} 时下发；默认 false，
 *     生产入口的 HSTS 由 WAF 提供，应用层默认不重复。</li>
 * </ul>
 */
public class SecurityHeadersFilter implements Filter {
    public static final String X_FRAME_OPTIONS = "X-Frame-Options";
    public static final String X_FRAME_OPTIONS_VALUE = "DENY";
    public static final String X_XSS_PROTECTION = "X-XSS-Protection";
    public static final String X_XSS_PROTECTION_VALUE = "1; mode=block";
    public static final String X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    public static final String X_CONTENT_TYPE_OPTIONS_VALUE = "nosniff";
    public static final String REFERRER_POLICY = "Referrer-Policy";
    public static final String REFERRER_POLICY_VALUE = "strict-origin-when-cross-origin";
    public static final String PERMISSIONS_POLICY = "Permissions-Policy";
    public static final String PERMISSIONS_POLICY_VALUE = "geolocation=(), microphone=(), camera=()";
    public static final String CONTENT_SECURITY_POLICY = "Content-Security-Policy";
    public static final String CONTENT_SECURITY_POLICY_VALUE = "default-src 'none'; frame-ancestors 'none'";
    public static final String STRICT_TRANSPORT_SECURITY = "Strict-Transport-Security";
    public static final String STRICT_TRANSPORT_SECURITY_VALUE = "max-age=31536000; includeSubDomains";

    private final boolean hstsEnabled;

    /**
     * @param hstsEnabled 是否下发 HSTS（对应 {@code Security.headers.hsts-enabled}，默认 false）
     */
    public SecurityHeadersFilter(boolean hstsEnabled) {
        this.hstsEnabled = hstsEnabled;
    }

    @Override
    public void doFilter(Context ctx, FilterChain chain) throws Throwable {
        apply(ctx);
        chain.doFilter(ctx);
    }

    /**
     * 写入全部安全响应头（在响应输出之前调用）
     */
    private void apply(Context ctx) {
        ctx.headerSet(X_FRAME_OPTIONS, X_FRAME_OPTIONS_VALUE);
        ctx.headerSet(X_XSS_PROTECTION, X_XSS_PROTECTION_VALUE);
        ctx.headerSet(X_CONTENT_TYPE_OPTIONS, X_CONTENT_TYPE_OPTIONS_VALUE);
        ctx.headerSet(REFERRER_POLICY, REFERRER_POLICY_VALUE);
        ctx.headerSet(PERMISSIONS_POLICY, PERMISSIONS_POLICY_VALUE);
        ctx.headerSet(CONTENT_SECURITY_POLICY, CONTENT_SECURITY_POLICY_VALUE);
        if (hstsEnabled) {
            ctx.headerSet(STRICT_TRANSPORT_SECURITY, STRICT_TRANSPORT_SECURITY_VALUE);
        }
    }
}
