package xyz.apleax.ALogin;

import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.Filter;
import org.noear.solon.core.handle.FilterChain;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * B4-2：精确白名单 CORS 过滤器（替换 Solon 自带的 {@code CrossFilter}）。
 * <p>
 * 行为约定：
 * <ul>
 *     <li>请求没有 Origin（或为空白）：不是跨域请求，不输出任何 {@code Access-Control-*} 头；
 *     OPTIONS 直接 204 结束，不落入鉴权。</li>
 *     <li>配置为 {@code *}（或空）：{@code Access-Control-Allow-Origin: *}，且<b>不</b>设置
 *     {@code Access-Control-Allow-Credentials}（fetch 规范不允许通配来源与凭证同用）。</li>
 *     <li>白名单精确匹配：{@code Access-Control-Allow-Origin: <origin>}、{@code Vary: Origin}、
 *     {@code Access-Control-Allow-Credentials: true}，并给出
 *     {@code Allow-Methods}/{@code Allow-Headers}/{@code Max-Age}；预检（OPTIONS）直接 204 结束。</li>
 *     <li>非白名单 Origin（含 {@code null}、后缀域、大小写/空白变体）：不输出任何
 *     {@code Access-Control-*} 头；预检直接 403 结束（不进入 Sa-Token 鉴权，避免返回 401 信封），
 *     实请求照常交给后续链路（浏览器因缺少 ACAO 不会把响应暴露给页面）。</li>
 * </ul>
 * 白名单来自 {@code cross.allow-origin}（英文逗号分隔）。匹配是精确字符串比较：不折叠大小写、
 * 不裁剪请求 Origin 的空白、不做 URL 归一化，也不支持子域通配。
 */
public class CorsFilter implements Filter {
    /**
     * 请求头
     */
    public static final String ORIGIN = "Origin";
    public static final String AC_REQUEST_HEADERS = "Access-Control-Request-Headers";
    /**
     * 响应头
     */
    public static final String AC_ALLOW_ORIGIN = "Access-Control-Allow-Origin";
    public static final String AC_ALLOW_CREDENTIALS = "Access-Control-Allow-Credentials";
    public static final String AC_ALLOW_METHODS = "Access-Control-Allow-Methods";
    public static final String AC_ALLOW_HEADERS = "Access-Control-Allow-Headers";
    public static final String AC_MAX_AGE = "Access-Control-Max-Age";
    public static final String VARY = "Vary";
    /**
     * 白名单来源允许的方法：与现有 controller 使用的 HTTP 方法一致
     */
    public static final String ALLOWED_METHODS = "GET, POST, PUT, DELETE, OPTIONS";
    /**
     * 预检结果缓存秒数（沿用原 CrossFilter 默认值 3600）
     */
    public static final int MAX_AGE_SECONDS = 3600;
    /**
     * 预检未携带 Access-Control-Request-Headers 时给出的默认允许头
     */
    public static final String DEFAULT_ALLOWED_HEADERS = "Content-Type, Authorization";
    private static final String WILDCARD = "*";
    private static final String NULL_ORIGIN = "null";

    private final boolean wildcard;
    private final Set<String> allowedOrigins;

    /**
     * @param configuredOrigins {@code cross.allow-origin} 的原始配置（可为空；英文逗号分隔）
     */
    public CorsFilter(String configuredOrigins) {
        Set<String> parsed = new LinkedHashSet<>();
        if (configuredOrigins != null) {
            for (String part : configuredOrigins.split(",")) {
                String token = part.trim();
                if (!token.isEmpty()) parsed.add(token);
            }
        }
        if (parsed.isEmpty() || parsed.contains(WILDCARD)) {
            this.wildcard = true;
            this.allowedOrigins = Set.of();
        } else {
            this.wildcard = false;
            this.allowedOrigins = Set.copyOf(parsed);
        }
    }

    /**
     * 是否处于通配 {@code *} 模式（日志/测试用）
     */
    public boolean wildcard() {
        return wildcard;
    }

    /**
     * 精确匹配白名单（不含通配模式）；{@code null} 字面量永不接受
     */
    public boolean isAllowedOrigin(String origin) {
        if (wildcard) return true;
        if (origin == null || origin.isEmpty() || NULL_ORIGIN.equalsIgnoreCase(origin)) return false;
        return allowedOrigins.contains(origin);
    }

    @Override
    public void doFilter(Context ctx, FilterChain chain) throws Throwable {
        String origin = ctx.header(ORIGIN);
        boolean preflight = "OPTIONS".equalsIgnoreCase(ctx.method());
        if (origin == null || origin.isBlank()) {
            // 不是 CORS 请求：不输出任何 Access-Control-* 头；OPTIONS 直接结束，避免落入鉴权
            if (preflight) {
                ctx.status(204);
                ctx.setHandled(true);
                return;
            }
            chain.doFilter(ctx);
            return;
        }
        if (wildcard) {
            // 通配来源：不带凭证；响应不随 Origin 变化，无需 Vary
            ctx.headerSet(AC_ALLOW_ORIGIN, WILDCARD);
            writeAllowListHeaders(ctx);
            if (preflight) {
                ctx.status(204);
                ctx.setHandled(true);
                return;
            }
            chain.doFilter(ctx);
            return;
        }
        // 非通配模式：响应随 Origin 变化，始终声明 Vary: Origin（含非白名单）
        ctx.headerSet(VARY, ORIGIN);
        if (!isAllowedOrigin(origin)) {
            // 非白名单：不输出任何 Access-Control-* 头；预检直接 403，不进入鉴权/路由
            if (preflight) {
                ctx.status(403);
                ctx.setHandled(true);
                return;
            }
            chain.doFilter(ctx);
            return;
        }
        ctx.headerSet(AC_ALLOW_ORIGIN, origin);
        ctx.headerSet(AC_ALLOW_CREDENTIALS, "true");
        writeAllowListHeaders(ctx);
        if (preflight) {
            ctx.status(204);
            ctx.setHandled(true);
            return;
        }
        chain.doFilter(ctx);
    }

    /**
     * 白名单/通配模式下允许的方法、头与缓存时间；Allow-Headers 优先回显浏览器预检请求的头列表
     */
    private static void writeAllowListHeaders(Context ctx) {
        String requestedHeaders = ctx.header(AC_REQUEST_HEADERS);
        String allowHeaders = requestedHeaders == null || requestedHeaders.isBlank()
                ? DEFAULT_ALLOWED_HEADERS : requestedHeaders;
        ctx.headerSet(AC_ALLOW_METHODS, ALLOWED_METHODS);
        ctx.headerSet(AC_ALLOW_HEADERS, allowHeaders);
        ctx.headerSet(AC_MAX_AGE, String.valueOf(MAX_AGE_SECONDS));
    }
}
