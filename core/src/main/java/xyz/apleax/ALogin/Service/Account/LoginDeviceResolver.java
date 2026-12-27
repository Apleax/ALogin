package xyz.apleax.ALogin.Service.Account;

import xyz.apleax.ALogin.Enum.LoginDevice;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * B5 DES-01：登录入口的设备（终端）归类纯函数，供 {@code Account.resolveDevice} 使用。
 * <p>
 * 只信服务端可验证的信号，不接受客户端自报：
 * <ol>
 *     <li>带<b>可解析的</b>进服临时 Token（{@code POST /Login?token=...}）→ {@link LoginDevice#GAME}；</li>
 *     <li>否则，带内部共享密钥头（仅 Geyser 扩展持有 {@code X-ALogin-Key}）且校验通过 → {@link LoginDevice#GAME}，
 *         并置独立内部标记 {@code internalProxy}（用于跳过 {@code last_login_ip} 写入，不能用 accountType 推断）；</li>
 *     <li>其余按网页端判定：优先 {@code Sec-CH-UA-Mobile: ?1}，其次移动 UA 标记（iPhone/iPad/Android/Mobile/
 *         Windows Phone 等），未知/空 UA 默认 {@link LoginDevice#WEB_PC}。</li>
 * </ol>
 * 任意伪造 token、未通过校验的密钥头都只会落入网页端判定，不会误判成 game。
 * <p>
 * <b>优先级（与旧 resolveDevice 行为一致）：</b>有效进服临时 Token 命中后立即返回 {@code GAME} 且
 * {@code internalProxy=false}，不再检查内部密钥头（因此同时带有效 token + 无效 key 不产生密钥告警）；
 * 只有未命中有效 token（未带、空白或无法解析）时才检查内部密钥头。
 * <p>
 * 独立成类是为了让归类矩阵可在 core 模块单测（{@code Account} 在 app 模块，无测试依赖）。
 *
 * @author Apleax
 */
public final class LoginDeviceResolver {
    /**
     * 客户端提示（Client Hint）头：明确声明移动端时为 {@code ?1}
     */
    public static final String HEADER_SEC_CH_UA_MOBILE = "Sec-CH-UA-Mobile";
    /**
     * 浏览器 UA 请求头
     */
    public static final String HEADER_USER_AGENT = "User-Agent";
    /**
     * UA 中的移动端标记（小写匹配）；未知/空 UA 默认桌面端
     */
    private static final List<String> MOBILE_UA_MARKERS = List.of(
            "iphone", "ipod", "ipad", "android", "mobile", "windows phone", "iemobile", "blackberry", "opera mini");

    private LoginDeviceResolver() {
    }

    /**
     * 入口归类结果。
     *
     * @param device            本次登录应使用的设备键（永不为 null）
     * @param internalProxy     是否由内部共享密钥代发（仅服务端置位，透传给 LoginBO）
     * @param gameTokenRejected 是否携带了无法解析/伪造的进服临时 token（调用方仅用于保留告警日志）
     * @param internalKeyRejected 是否携带了未通过校验的内部密钥头（调用方仅用于保留告警日志）
     */
    public record Resolution(LoginDevice device, boolean internalProxy,
                             boolean gameTokenRejected, boolean internalKeyRejected) {
    }

    /**
     * 按优先级归类登录入口设备。
     *
     * @param gameToken         query 参数 {@code token} 的原始值（可为 null/空白）
     * @param gameTokenValid    临时 Token 解析谓词（仅对非空白值调用；null 视为不可解析）
     * @param internalKey       请求头 {@code X-ALogin-Key} 的原始值（可为 null/空白）
     * @param internalKeyValid  共享密钥校验谓词（仅对非空白值调用；null 视为不通过）
     * @param secChUaMobile     {@code Sec-CH-UA-Mobile} 原始值（可为 null）
     * @param userAgent         {@code User-Agent} 原始值（可为 null）
     */
    public static Resolution resolve(String gameToken, Predicate<String> gameTokenValid,
                                     String internalKey, Predicate<String> internalKeyValid,
                                     String secChUaMobile, String userAgent) {
        if (gameToken != null && !gameToken.isBlank()) {
            if (gameTokenValid != null && gameTokenValid.test(gameToken)) {
                // 旧行为：可解析的进服临时 Token 立即按 GAME 返回，不再检查内部密钥头（不置 internalProxy、不告警）
                return new Resolution(LoginDevice.GAME, false, false, false);
            }
        }
        boolean gameTokenRejected = gameToken != null && !gameToken.isBlank();
        boolean internalProxy = false;
        boolean internalKeyRejected = false;
        LoginDevice device = null;
        if (internalKey != null && !internalKey.isBlank()) {
            if (internalKeyValid != null && internalKeyValid.test(internalKey)) {
                // 仅当未命中有效进服 Token 时才由内部密钥判为 GAME 并置 internalProxy：real_ip 是扩展机而非玩家
                internalProxy = true;
                device = LoginDevice.GAME;
            } else {
                internalKeyRejected = true;
            }
        }
        if (device == null) device = resolveWebDevice(secChUaMobile, userAgent);
        return new Resolution(device, internalProxy, gameTokenRejected, internalKeyRejected);
    }

    /**
     * 网页端设备归类：{@code Sec-CH-UA-Mobile: ?1} 优先，其次 UA 移动标记，否则桌面端。
     * 两者是"或"的关系：{@code ?1} 即使配桌面 UA 也判移动；{@code ?0}/缺失/非法值则继续看 UA。
     */
    public static LoginDevice resolveWebDevice(String secChUaMobile, String userAgent) {
        if (isMobileClientHint(secChUaMobile) || isMobileUserAgent(userAgent)) return LoginDevice.WEB_MOBILE;
        return LoginDevice.WEB_PC;
    }

    /**
     * 仅精确的 {@code ?1}（忽略首尾空白）视为移动端声明；{@code ?0}、缺失、任意自报字符串都忽略。
     */
    public static boolean isMobileClientHint(String secChUaMobile) {
        return secChUaMobile != null && "?1".equals(secChUaMobile.trim());
    }

    /**
     * UA 是否含已知移动端标记（大小写不敏感）；null/空/未知 UA 返回 false（默认桌面端）。
     */
    public static boolean isMobileUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) return false;
        String normalized = userAgent.toLowerCase(Locale.ROOT);
        for (String marker : MOBILE_UA_MARKERS) {
            if (normalized.contains(marker)) return true;
        }
        return false;
    }
}
