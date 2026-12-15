package xyz.apleax.ALogin.Enum;

import lombok.Getter;

/**
 * 登录设备（终端）类型。
 * <p>
 * 这是 Sa-Token 的 loginDeviceType 维度（{@code StpUtil.login(id, device)} 的第二个参数），只决定
 * {@code sa-token.is-concurrent=false} 时"同端互斥"的范围：同一 device 的新登录会顶掉旧登录，
 * 不同 device 之间互不影响。
 * <p>
 * B5 DES-01 起固定为三个键：
 * <ul>
 *     <li>{@link #WEB_PC}（{@code web_pc}）：桌面端网页，含未知/空 UA 的默认归类；</li>
 *     <li>{@link #WEB_MOBILE}（{@code web_mobile}）：移动端网页（Sec-CH-UA-Mobile: ?1 或移动 UA 标记）；</li>
 *     <li>{@link #GAME}（{@code game}）：游戏客户端，同时承载 Java 版与基岩版（同一账号只对应一个 UUID，
 *         Java/基岩不能同时进游戏，原独立的 {@code bedrock} 键已合并到此）。</li>
 * </ul>
 * <p>
 * 它<b>不是</b>登录凭证类型（邮箱/账号/正版 UUID/基岩 XUID，见 {@link AccountType}）。把凭证类型当 device
 * 传入会让顶号边界随"玩家用哪种方式登录"漂移（同一个 {@code email} 会同时覆盖网页、Java 客户端与基岩表单
 * 三个真实终端）。凭证类型请用 {@code StpUtil.getTokenSession().set("loginMethod", ...)} 记录，仅作审计。
 * <p>
 * 生产重启清空内存 AToken，旧 {@code web}/{@code bedrock} 键不再签发也不做兼容映射。
 *
 * @author Apleax
 */
@Getter
public enum LoginDevice {
    /**
     * 桌面端网页（含未知/空 UA 的默认归类）
     */
    WEB_PC("web_pc", "桌面端网页"),
    /**
     * 移动端网页
     */
    WEB_MOBILE("web_mobile", "移动端网页"),
    /**
     * 游戏客户端（Java 版与基岩版共用同一个 game 键）
     */
    GAME("game", "Java/基岩游戏客户端");

    private final String key;
    private final String value;

    LoginDevice(String key, String value) {
        this.key = key;
        this.value = value;
    }

    /**
     * 是否为网页端（{@link #WEB_PC}/{@link #WEB_MOBILE}）。
     * <p>
     * 登录限流等按"网页端 / 游戏端"分流的逻辑必须用它，同时覆盖两个网页键；
     * 仅 {@code null} 或 {@link #GAME} 走非网页分支。
     */
    public boolean isWeb() {
        return this == WEB_PC || this == WEB_MOBILE;
    }

    /**
     * 按 Sa-Token 的 deviceType 键判断是否网页端（{@code null}/未知值/旧的 {@code web} 键一律返回 false，fail-closed）。
     * 供网页 API 设备白名单使用：仅 {@code web_pc}/{@code web_mobile} 键 AToken 放行。
     */
    public static boolean isWebKey(String key) {
        return WEB_PC.key.equals(key) || WEB_MOBILE.key.equals(key);
    }

    public static LoginDevice getValueByKey(String key) {
        for (LoginDevice value : values()) if (value.key.equals(key)) return value;
        return null;
    }

    @SuppressWarnings("unused")
    public static String getKeyByValue(LoginDevice value) {
        for (LoginDevice v : values()) if (v.equals(value)) return v.key;
        return null;
    }
}
