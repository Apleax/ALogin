package xyz.apleax.ALogin.Command;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.ArgumentParserType;
import net.minestom.server.command.CommandSender;
import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.arguments.Argument;
import net.minestom.server.command.builder.arguments.ArgumentLiteral;
import net.minestom.server.command.builder.arguments.ArgumentType;
import net.minestom.server.command.builder.arguments.ArgumentWord;
import net.minestom.server.entity.Player;
import net.minestom.server.network.NetworkBuffer;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.NonNull;
import org.noear.dami2.Dami;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Condition;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import xyz.apleax.ALogin.Config.PermissionProperties;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.PremiumAssertion;
import xyz.apleax.ALogin.Service.Account.Argon2Gate;
import xyz.apleax.ALogin.Service.Account.LoginServiceImpl;
import xyz.apleax.ALogin.Service.Account.LoginSessionCompleter;
import xyz.apleax.ALogin.Service.Account.LoginThrottleService;
import xyz.apleax.ALogin.Service.Account.PepperService;
import xyz.apleax.ALogin.Service.Account.PepperUpgradeWriter;
import xyz.apleax.ALogin.Service.Permission.PermissionService;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.TwoFactor.AccountLockGuard;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorChallengeService;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorService;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;
import xyz.apleax.ALogin.Util.RandomStringUtils;
import xyz.apleax.ALogin.Util.TransferAddress;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 游戏内 /l 登录指令：耗时操作（缓存加载/密码哈希/数据库写入）在独立线程执行，避免阻塞 tick 线程
 *
 * @author Apleax
 */
@Slf4j
@Managed
@Condition(onClass = MinecraftServer.class)
public class LoginCommand extends Command implements LifecycleBean {
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+@[A-Za-z0-9]+(\\.[A-Za-z0-9-]+)+$");
    private static final long ATTEMPT_COOLDOWN_MILLIS = 1_000L;
    static final String USAGE = "用法: /l <邮箱> <密码>；开启双因素认证后还需输入 /l code <6位动态码>";
    static final String TWO_FACTOR_PROMPT = "密码验证成功，请输入 /l code <6位动态码>";
    static final String TWO_FACTOR_EXPIRED = "验证已过期，请重新输入邮箱和密码登录";

    private final TransferAddress transfer = TransferAddress.parse(Solon.cfg().get("minestom.transfer"));
    private final String cookieKey = Solon.cfg().get("minestom.cookie-key");
    private final ExecutorService loginExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, Long> lastAttempts = new ConcurrentHashMap<>();

    private final PremiumAssertionService assertionService;
    private final TwoFactorService twoFactorService;
    private final AccountLockGuard accountLock;
    private final LoginSessionCompleter sessionCompleter;
    private final GameTwoFactorPendingService pendingChallenges;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final PasswordEncryptor encryptor;
    private final EncryptorSelector selector;
    private final PepperService pepper;
    private final Argon2Gate argon2Gate;
    private final LoginThrottleService throttle;
    private final PepperUpgradeWriter pepperUpgradeWriter;

    public LoginCommand(@Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                        @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
                        @Inject("Algorithm") PasswordEncryptor encryptor,
                        EncryptorSelector selector,
                        PepperService pepper,
                        Argon2Gate argon2Gate,
                        LoginThrottleService throttle,
                        PepperUpgradeWriter pepperUpgradeWriter,
                        PremiumAssertionService assertionService,
                        PermissionService permissionService,
                        TwoFactorService twoFactorService,
                        AccountLockGuard accountLock,
                        LoginSessionCompleter sessionCompleter,
                        GameTwoFactorPendingService pendingChallenges) {
        super("login", "l");
        this.assertionService = assertionService;
        this.twoFactorService = twoFactorService;
        this.accountLock = accountLock;
        this.sessionCompleter = sessionCompleter;
        this.pendingChallenges = pendingChallenges;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.encryptor = encryptor;
        this.selector = selector;
        this.pepper = pepper;
        this.argon2Gate = argon2Gate;
        this.throttle = throttle;
        this.pepperUpgradeWriter = pepperUpgradeWriter;

        setDefaultExecutor((sender, _) -> sender.sendMessage(USAGE));

        GreedyCredentials credentials = new GreedyCredentials("'邮箱' '密码'");

        ArgumentLiteral codeLiteral = ArgumentType.Literal("code");
        ArgumentWord codeWord = ArgumentType.Word("code");
        addSyntax((sender, context) -> {
            if (!(sender instanceof Player player)) return;
            String code = context.get(codeWord);
            long now = System.currentTimeMillis();
            Long previous = lastAttempts.put(player.getUuid(), now);
            if (previous != null && now - previous < ATTEMPT_COOLDOWN_MILLIS) {
                sender.sendMessage("操作过于频繁，请稍后再试");
                return;
            }
            loginExecutor.submit(() -> {
                try {
                    verifyTwoFactor(player, code);
                } catch (Exception e) {
                    log.warn("双因素验证指令处理异常，player={}: {}", player.getUuid(), e.getMessage());
                    player.sendMessage("登录失败，请稍后再试");
                }
            });
        }, codeLiteral, codeWord);

        addSyntax((sender, context) -> {
            String input = context.get(credentials);
            int split = input.indexOf(' ');
            if (split <= 0 || split == input.length() - 1) {
                sender.sendMessage(USAGE);
                return;
            }
            String emailStr = input.substring(0, split);
            String passwordStr = input.substring(split + 1);
            if (!isEmail(emailStr)) {
                sender.sendMessage("邮箱格式错误");
                return;
            }
            if (!(sender instanceof Player player)) return;
            long now = System.currentTimeMillis();
            Long previous = lastAttempts.put(player.getUuid(), now);
            if (previous != null && now - previous < ATTEMPT_COOLDOWN_MILLIS) {
                sender.sendMessage("操作过于频繁，请稍后再试");
                return;
            }
            loginExecutor.submit(() -> {
                try {
                    // 权限鉴定会走 HTTP，必须在虚拟线程内执行；未配置权限（返回 null）时保持原有行为
                    try {
                        // 同一指令可能命中多条规则，全部生效（逻辑与）；group 即 LuckPerms 权限组
                        for (PermissionProperties.Command.Rule rule : permissionService.matchCommandRules(getNames())) {
                            if (rule.permission() != null && !rule.permission().isBlank()
                                    && !permissionService.hasPermission(player.getUuid(), rule.permission())) {
                                player.sendMessage("你没有权限执行该指令");
                                return;
                            }
                            if (rule.group() != null && !rule.group().isBlank()
                                    && !permissionService.hasGroup(player.getUuid(), rule.group())) {
                                player.sendMessage("你没有权限执行该指令");
                                return;
                            }
                        }
                    } catch (Exception e) {
                        // 鉴定异常按无权限处理，与 PermissionService 的 fail-closed 策略保持一致
                        log.warn("指令权限鉴定异常，player={}，指令={}: {}", player.getUuid(), getName(), e.getMessage());
                        player.sendMessage("你没有权限执行该指令");
                        return;
                    }
                    doLogin(player, emailStr, passwordStr);
                } catch (Exception e) {
                    log.warn("登录指令处理异常，player={}: {}", player.getUuid(), e.getMessage());
                    player.sendMessage("登录失败，请稍后再试");
                }
            });
        }, credentials);
    }

    @Override
    public void stop() {
        loginExecutor.shutdownNow();
    }

    /**
     * 校验并完成登录，写入进服 cookie 后转移玩家；密码按账号记录的算法验证（存量账号可能使用旧算法）
     */
    private void doLogin(Player player, String emailStr, String passwordStr) {
        // realIp 前移：验密前就要用于 IP 冷却（规格 §3.3），未知账号分支同样要计入 IP 维度并受冷却约束（B3-2）；
        // 只取纯 IP，InetSocketAddress#toString 会带 "/" 和端口
        String realIp = ((InetSocketAddress) player.getPlayerConnection().getRemoteAddress()).getHostString();
        String account = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, emailStr));
        if (account == null) {
            replyUnknownAccount(player, realIp);
            return;
        }
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) {
            replyUnknownAccount(player, realIp);
            return;
        }

        Integer pepperVersion;
        String storedAlgorithm;
        try {
            // 游戏端准入（规格 §3.2）：挑战态不验密（401012）、锁定（429002）、IP 冷却（429003）
            throttle.assertPasswordAttempt(account, LoginDevice.GAME, realIp);

            pepperVersion = accountPO.getPepperVersion();
            if (pepperVersion != null && !pepper.isKnown(pepperVersion)) {
                throw ApiException.withData(ErrorCode.PEPPER_VERSION_EXPIRED, Map.of("resetRequired", true));
            }
            // 只要账号记录了 pepper 版本就必须用文件里的 secret 验证（与 enabled 开关无关，回滚安全见规格 §3.5）
            byte[] pepperSecret = pepperVersion == null ? null : pepper.secret(pepperVersion);

            PasswordEncryptor validator = encryptor;
            storedAlgorithm = accountPO.getAlgorithm();
            if (storedAlgorithm != null && !storedAlgorithm.isBlank()) {
                validator = selector.select(storedAlgorithm);
                if (validator == null) {
                    log.error("账号 [{}] 使用的加密算法 [{}] 已不可用", account, storedAlgorithm);
                    player.sendMessage("该账号使用的加密算法已失效，请联系管理员");
                    return;
                }
            }
            PasswordEncryptor chosen = validator;
            byte[] secret = pepperSecret;
            String passwordHex = secret == null
                    ? argon2Gate.call(() -> chosen.encrypt(passwordStr, accountPO.getSalt()))
                    : argon2Gate.call(() -> chosen.encrypt(passwordStr, accountPO.getSalt(), secret));
            if (!accountPO.getPassword().equals(passwordHex)) {
                // 由限流服务按 §3.2 判定：普通失败 401005；第 3 次失败直接锁定 429002。契约上总是抛异常。
                throttle.recordAdmittedPasswordFailure(account, LoginDevice.GAME, realIp, AccountType.EMAIL);
                // 防御：正常不可达；文案与"未知邮箱"分支必须完全一致（B3-2）
                player.sendMessage(credentialMismatchMessage());
                return;
            }
            // 密码正确：删除限流行（清零窗口计数；游戏端第 3 次失败会直接锁定，成功必须解锁）
            throttle.recordSuccess(account);
        } catch (ApiException e) {
            // 401012/429002/429003/401014/429004/401005 按错误码给规格 §3.2 的中文提示；
            // 未识别的错误码（含中断/数据库故障）交给外层 catch 兜底，不能被吞成通用提示
            if (!sendApiFailure(player, e)) throw e;
            return;
        }

        // 密码正确：pepper 懒升级（与网页登录同一规则：CAS 守卫 + 写库失败只 WARN）
        upgradePepperIfNeeded(account, passwordStr, accountPO.getPassword(), accountPO.getSalt(),
                pepperVersion, storedAlgorithm);

        SaTokenContextMockUtil.setMockContext();
        try {
            // pepper 升级可能已改写口令哈希：取升级后的行给挑战记录口令版本摘要。
            AccountPO currentAccount = accountCache.get(account);
            if (currentAccount == null) currentAccount = accountPO;
            AccountPO fingerprintAccount = currentAccount;
            String tokenValue = accountLock.withLock(account, () -> {
                TwoFactorChallengeService.Issued issued = twoFactorService.issueChallengeIfEnabled(
                        account, fingerprintAccount, LoginDevice.GAME, false, realIp, AccountType.EMAIL, null);
                if (issued != null) {
                    pendingChallenges.put(player.getUuid(), issued.challengeToken(), issued.expiresAt(), account);
                    player.sendMessage(TWO_FACTOR_PROMPT);
                    return null;
                }
                SaTokenInfo info = sessionCompleter.completePasswordLogin(account, AccountType.EMAIL,
                        LoginDevice.GAME, false, realIp, null, false);
                return info.getTokenValue();
            });
            if (tokenValue == null) return;
            completeGameSession(player, account, tokenValue);
        } finally {
            SaTokenContextMockUtil.clearContext();
        }
    }

    /**
     * 游戏内第二步：只认该玩家 UUID 当前待验证状态对应的挑战，不重新收邮箱密码。
     * 动态码/令牌永不写日志或回显。
     */
    private void verifyTwoFactor(Player player, String code) {
        GameTwoFactorPendingService.Pending pending = pendingChallenges.get(player.getUuid());
        if (pending == null) {
            player.sendMessage(TWO_FACTOR_EXPIRED);
            return;
        }
        SaTokenContextMockUtil.setMockContext();
        try {
            SaTokenInfo info;
            try {
                info = twoFactorService.verifyLogin(pending.challengeToken(), code);
            } catch (ApiException e) {
                if (e.errorCode() == ErrorCode.TWO_FACTOR_THROTTLED) {
                    pendingChallenges.remove(player.getUuid(), pending);
                } else if (e.errorCode() == ErrorCode.TWO_FACTOR_INVALID
                        && !twoFactorService.isLoginChallengeActive(pending.challengeToken())) {
                    if (pendingChallenges.remove(player.getUuid(), pending)) player.sendMessage(TWO_FACTOR_EXPIRED);
                    return;
                }
                if (!sendApiFailure(player, e)) throw e;
                return;
            }
            // 校验期间玩家可能已重新提交密码产生新 pending；旧回调不得删除新状态，也不得越权收尾。
            if (!pendingChallenges.remove(player.getUuid(), pending)) return;
            completeGameSession(player, pending.account(), info == null ? null : info.getTokenValue());
        } finally {
            SaTokenContextMockUtil.clearContext();
        }
    }

    /**
     * 已验证的 /l 会话统一收尾：正版首次绑定兜底 → 写进服 Cookie → 转移。密码首步被 2FA 拦下时不会走到这里。
     */
    private void completeGameSession(Player player, String account, String tokenValue) {
        if (tokenValue == null || tokenValue.isBlank()) {
            log.warn("登录指令处理失败：无法获取会话 token，account={}", account);
            player.sendMessage("登录失败，请稍后再试");
            return;
        }
        PremiumAssertion assertion = assertionService.get(player.getUuid());
        if (assertion != null) Dami.bus().send("PremiumBind", Map.of("account", account,
                "premiumUuid", assertion.uuid().toString(),
                "premiumName", assertion.name() == null ? "" : assertion.name()));
        player.getPlayerConnection().storeCookie(cookieKey + ":token", tokenValue.getBytes(StandardCharsets.UTF_8));
        player.getPlayerConnection().transfer(transfer.host(), transfer.port());
    }

    /**
     * 游戏端 pepper 懒升级（T4）：与网页登录同一规则——旧哈希用 current secret 重算，经
     * {@link PepperUpgradeWriter} 的 CAS 守卫回写（红队 A#1）并失效 AccountCache；写库失败只 WARN。
     * <p>
     * 限流状态机在 {@link #doLogin(Player, String, String)} 里先于本方法执行；升级的第二次哈希重新获取
     * Argon2 闸门许可（不嵌套）。若 CAS 0 行（登录期间密码已被重置），放弃升级并保留新密码。
     */
    private void upgradePepperIfNeeded(String account, String passwordStr, String expectedPassword,
                                       String expectedSalt, Integer pepperVersion, String storedAlgorithm) {
        if (!pepper.enabled()) return;
        int currentVersion = pepper.current();
        if (pepperVersion != null && pepperVersion == currentVersion
                && "ARGON2".equalsIgnoreCase(storedAlgorithm)) {
            return;
        }
        PasswordEncryptor argon2 = selector.select("ARGON2");
        if (argon2 == null) {
            log.warn("游戏端 pepper 升级跳过：未注册 Argon2 加密器，account={}", account);
            return;
        }
        byte[] currentSecret = pepper.secret(currentVersion);
        if (currentSecret == null) {
            log.warn("游戏端 pepper 升级跳过：current 版本 {} 的 secret 不存在，account={}", currentVersion, account);
            return;
        }
        String newSalt = RandomStringUtils.generateLowerUpper(32);
        String newHash;
        try {
            newHash = argon2Gate.call(() -> argon2.encrypt(passwordStr, newSalt, currentSecret));
        } catch (ApiException e) {
            if (e.errorCode() == ErrorCode.LOGIN_BUSY) {
                log.warn("游戏端 pepper 升级重哈希排队超时，本次跳过升级仍允许登录，account={}", account);
                return;
            }
            throw e;
        } catch (RuntimeException e) {
            log.warn("游戏端 pepper 升级重哈希失败，本次跳过升级，account={}: {}", account, e.toString());
            return;
        }
        boolean upgraded;
        try {
            // CAS：WHERE account=? AND password=? AND salt=? AND pepper_version [IS NULL|=?]
            upgraded = pepperUpgradeWriter.casUpgrade(account, expectedPassword, expectedSalt, pepperVersion,
                    newHash, newSalt, "ARGON2", currentVersion);
        } catch (RuntimeException e) {
            log.warn("游戏端 pepper 升级写库失败，本次仍允许登录（下次登录重试），account={}: {}", account, e.toString());
            return;
        }
        if (upgraded) {
            log.info("游戏端账号 [{}] 的密码哈希已升级到 Argon2+pepper（版本 {}）", account, currentVersion);
        }
    }

    /**
     * B3-2：游戏端"未知邮箱 / 账号对象缺失"分支——与"已知账号错密码"完全一致的文案与成本：
     * 先判 IP 冷却，再跑一次 dummy Argon2（固定输入、走闸门、常量时间比较、结果忽略），
     * 只计入 IP 维度失败（不建 login_throttle 行、不触发挑战/锁定），最后回统一文案。
     * <p>
     * 与网页登录 {@code LoginServiceImpl#unknownAccountFailure} 同一套语义；429003/429004 仍走既有文案映射。
     */
    private void replyUnknownAccount(Player player, String realIp) {
        try {
            // 冷却中快速失败（不跑 dummy，避免冷却期被用来放大 Argon2 消耗）
            throttle.assertIpNotCooling(realIp);
            LoginServiceImpl.dummyPasswordCheck(argon2Gate, pepper, selector);
            throttle.recordUnknownAccountFailure(realIp);
            player.sendMessage(credentialMismatchMessage());
        } catch (ApiException e) {
            if (!sendApiFailure(player, e)) throw e;
        }
    }

    /**
     * 401005 的统一玩家文案（未知邮箱与已知账号错密码两个分支必须都用它，保证逐字一致）。
     * <p>
     * 包级可见供单测直接断言"两个分支用的是同一文案"。
     */
    static String credentialMismatchMessage() {
        return gameFailureMessage(ErrorCode.CREDENTIAL_MISMATCH, null);
    }

    /**
     * 把限流/pepper 的错误码映射成规格 §3.2 的游戏内中文提示。
     *
     * @return {@code true} 表示已识别并提示；{@code false} 表示未识别的错误码，交由外层兜底
     */
    private boolean sendApiFailure(Player player, ApiException e) {
        String message = gameFailureMessage(e.errorCode(), e.data());
        if (message == null) return false;
        player.sendMessage(message);
        return true;
    }

    /**
     * 游戏端失败文案的纯函数（包级可见，供单测直接断言；不改变 {@link #sendApiFailure} 的行为与文本）。
     * <p>
     * 文案逐字取规格 §3.2：401012「该账号需要在网页完成验证后再登录」；
     * 429002「账号已锁定，请 X 分钟后重试，或到网页重置密码」（X 由 {@code data.retryAfterSeconds} 向上取整，至少 1）；
     * 429003/429004「登录请求过多，请稍后再试」；401014「你已长时间未登录，请先到网页重置密码」；
     * 401005「邮箱或密码错误」。
     *
     * @param code 业务错误码
     * @param data 异常携带的数据（429002 需要其中的 {@code retryAfterSeconds}；可为 null 或非 Map）
     * @return 提示文案；未识别的错误码返回 {@code null}
     */
    static String gameFailureMessage(ErrorCode code, Object data) {
        return switch (code) {
            case LOGIN_CHALLENGE_REQUIRED -> "该账号需要在网页完成验证后再登录";
            case LOGIN_LOCKED -> "账号已锁定，请 " + ceilRetryMinutes(data) + " 分钟后重试，或到网页重置密码";
            case LOGIN_IP_THROTTLED, LOGIN_BUSY -> "登录请求过多，请稍后再试";
            case PEPPER_VERSION_EXPIRED -> "你已长时间未登录，请先到网页重置密码";
            case CREDENTIAL_MISMATCH -> AccountType.EMAIL.getValue() + "或密码错误";
            case TWO_FACTOR_INVALID -> "动态令牌错误或已失效";
            case TWO_FACTOR_THROTTLED -> "动态令牌尝试过多，请 " + ceilRetryMinutes(data) + " 分钟后重试";
            case TWO_FACTOR_UNAVAILABLE -> "双因素验证服务暂不可用，请稍后重试";
            default -> null;
        };
    }

    /**
     * 429002 的 {@code data.retryAfterSeconds} → 分钟数（向上取整，至少 1 分钟）
     */
    private static long ceilRetryMinutes(Object data) {
        if (data instanceof Map<?, ?> map && map.get("retryAfterSeconds") instanceof Number n) {
            return Math.max(1L, Math.ceilDiv(Math.max(1L, n.longValue()), 60L));
        }
        return 1L;
    }

    private boolean isEmail(String input) {
        return EMAIL_PATTERN.matcher(input).matches();
    }

    private static final class GreedyCredentials extends Argument<String> {

        private GreedyCredentials(String id) {
            super(id, true, true);
        }

        @Override
        public @NonNull String parse(@NonNull CommandSender sender, @NonNull String input) {
            return input;
        }

        @Override
        public @NonNull ArgumentParserType parser() {
            return ArgumentParserType.STRING;
        }

        @Override
        public byte[] nodeProperties() {
            return NetworkBuffer.makeArray(NetworkBuffer.VAR_INT, 2);
        }
    }
}
