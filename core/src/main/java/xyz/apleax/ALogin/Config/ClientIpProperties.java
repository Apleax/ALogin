package xyz.apleax.ALogin.Config;

import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Util.ClientIp;

import java.util.Set;

/**
 * 客户端 IP 解析配置（对应 {@code ALogin/config.yml} 的 {@code Security.client-ip} 节点）。
 * <p>
 * 沿用静态 {@code @Inject} 字段风格（同 {@link AvatarConfig}）：外置 config.yml 不会自动补新键，
 * 缺节点时必须按"未配置"处理（默认不信任任何转发头），而不是让启动失败。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class ClientIpProperties {
    /**
     * 受信代理 IP 白名单：逗号分隔的 IP 字面量；默认空 = 不信任任何转发头
     */
    @Inject("${Security.client-ip.trusted-proxies:}")
    private static String trustedProxiesRaw;

    /**
     * 解析结果缓存（配置在进程生命周期内不变；避免每请求 split）
     */
    private static volatile Set<String> trustedProxySet;

    /**
     * 受信代理集合（小写规范化的 IP 字面量）；配置为空/非法时返回空集（安全默认）
     */
    public static Set<String> trustedProxies() {
        Set<String> cached = trustedProxySet;
        if (cached != null) return cached;
        String raw = trustedProxiesRaw;
        Set<String> parsed = ClientIp.parseTrustedProxies(raw);
        if (raw != null && !raw.isBlank()) {
            int configured = 0;
            for (String part : raw.split(",")) if (!part.isBlank()) configured++;
            if (parsed.size() < configured) {
                log.warn("Security.client-ip.trusted-proxies 含非法项（只接受 IPv4/IPv6 字面量），已忽略；"
                        + "有效项 {} 个 / 配置项 {} 个", parsed.size(), configured);
            }
            if (!parsed.isEmpty()) {
                log.info("已启用受信代理 IP 白名单：{}（仅这些对端会被采信 X-Forwarded-For / X-Real-IP）", parsed);
            }
        }
        trustedProxySet = parsed;
        return parsed;
    }
}
