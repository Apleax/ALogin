package xyz.apleax.ALogin.Service.Account;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import org.noear.solon.Solon;
import org.noear.solon.SolonProps;
import xyz.apleax.ALogin.Enum.LoginDevice;

import java.util.function.Function;

/**
 * B5 DES-01 A：{@code game} 键 AToken 的统一签发策略（{@code /l}、{@code /Login?token=<Token>}、正版自动登录、
 * 基岩免密/表单密码登录四处入口共用）。
 * <p>
 * Sa-Token 1.46 的 {@link SaLoginParameter} 支持按次登录覆盖 {@code timeout}/{@code activeTimeout}：
 * <ul>
 *     <li>{@code Security.game-atoken.timeout-seconds}（默认 {@value #DEFAULT_TIMEOUT_SECONDS}）：game 键 AToken 绝对有效期；</li>
 *     <li>{@code Security.game-atoken.active-timeout-seconds}（默认 {@value #DEFAULT_ACTIVE_TIMEOUT_SECONDS}）：game 键 AToken
 *         闲置冻结窗口。与 timeout 对齐而非更短：Sa-Token 的 {@code getLoginIdByToken}（{@code /GameProfile} 校验路径）
 *         不刷新 last-active，若闲置窗口小于玩家连续在线/重连换服的间隔（例如 2 小时），在线玩家重连会被冻结成
 *         {@code 404008} 断链（B5-0 审计 §2.4–2.5）；对齐后保持"登录后 24 小时绝对有效"的语义。</li>
 * </ul>
 * 配置项均为可选：缺省、空白、非数字或 ≤0 一律回退默认值（不新增必填配置）。网页 {@code web_pc}/{@code web_mobile}
 * 键不经过本策略，继续使用 {@code app.yml} 的全局 {@code timeout}/{@code active-timeout}（30 天 / 2 天）。
 * <p>
 * <b>框架注意</b>：Sa-Token 1.46 只有在全局 {@code sa-token.dynamic-active-timeout: true} 时才会采纳 per-token
 * {@code activeTimeout}（{@code app/src/main/resources/app.yml} 已开启）；未开启时 {@code setActiveTimeout} 被框架忽略，
 * 回退全局 {@code active-timeout}（172800s）。{@link #loginParameter(long, long)} 只负责构造参数，不改全局开关。
 * <p>
 * 不修改 {@code is-concurrent}/{@code is-share}：{@link SaLoginParameter#create()} 按当前全局配置快照其余默认值，
 * 同端互斥行为与普通登录一致。
 *
 * @author Apleax
 */
public final class GameATokenPolicy {
    /**
     * game 键 AToken 绝对有效期可选配置（秒）
     */
    public static final String CONFIG_TIMEOUT_KEY = "Security.game-atoken.timeout-seconds";
    /**
     * game 键 AToken 闲置冻结窗口可选配置（秒）
     */
    public static final String CONFIG_ACTIVE_TIMEOUT_KEY = "Security.game-atoken.active-timeout-seconds";
    /**
     * 默认绝对有效期：86400s（1 天）
     */
    public static final long DEFAULT_TIMEOUT_SECONDS = 86_400L;
    /**
     * 默认闲置冻结窗口：86400s（与绝对有效期对齐，见类注释）
     */
    public static final long DEFAULT_ACTIVE_TIMEOUT_SECONDS = 86_400L;

    private GameATokenPolicy() {
    }

    /**
     * 用当前配置（缺省/非法回退默认）构造 game 键登录参数。
     */
    public static SaLoginParameter loginParameter() {
        return loginParameter(timeoutSeconds(), activeTimeoutSeconds());
    }

    /**
     * 读取生效的 game 键 AToken 绝对有效期（秒）。
     */
    public static long timeoutSeconds() {
        return timeoutSeconds(GameATokenPolicy::configValue);
    }

    /**
     * 读取生效的 game 键 AToken 闲置冻结窗口（秒）。
     */
    public static long activeTimeoutSeconds() {
        return activeTimeoutSeconds(GameATokenPolicy::configValue);
    }

    /**
     * 从给定配置读取器解析绝对有效期（包级可见，单测直接注入缺省/非法值）。
     */
    static long timeoutSeconds(Function<String, String> lookup) {
        return parsePositiveSeconds(lookup == null ? null : lookup.apply(CONFIG_TIMEOUT_KEY), DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * 从给定配置读取器解析闲置冻结窗口（包级可见，单测直接注入缺省/非法值）。
     */
    static long activeTimeoutSeconds(Function<String, String> lookup) {
        return parsePositiveSeconds(lookup == null ? null : lookup.apply(CONFIG_ACTIVE_TIMEOUT_KEY),
                DEFAULT_ACTIVE_TIMEOUT_SECONDS);
    }

    /**
     * 构造 game 键登录参数：{@code device=game} 且覆盖 {@code timeout}/{@code activeTimeout}。
     *
     * @param timeoutSeconds       绝对有效期（秒）；≤0 回退默认 86400
     * @param activeTimeoutSeconds 闲置冻结窗口（秒）；≤0 回退默认 86400
     */
    public static SaLoginParameter loginParameter(long timeoutSeconds, long activeTimeoutSeconds) {
        return SaLoginParameter.create()
                .setDeviceType(LoginDevice.GAME.getKey())
                .setTimeout(positiveOr(timeoutSeconds, DEFAULT_TIMEOUT_SECONDS))
                .setActiveTimeout(positiveOr(activeTimeoutSeconds, DEFAULT_ACTIVE_TIMEOUT_SECONDS));
    }

    /**
     * 以 game 键登录并签发 AToken（调用方随后写 {@code loginMethod} 等自身逻辑不变）。
     */
    public static void login(Object account) {
        StpUtil.login(account, loginParameter());
    }

    static long parsePositiveSeconds(String raw, long fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long positiveOr(long value, long fallback) {
        return value > 0 ? value : fallback;
    }

    /**
     * 读取 Solon 配置；Solon 未启动（如纯单测）或读取异常时按缺省处理。
     */
    private static String configValue(String key) {
        SolonProps cfg = Solon.cfg();
        if (cfg == null) return null;
        try {
            return cfg.get(key);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
