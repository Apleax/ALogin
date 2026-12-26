package xyz.apleax.ALogin.Geyser;

import org.geysermc.cumulus.form.CustomForm;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.event.bedrock.SessionJoinEvent;
import org.geysermc.geyser.api.event.java.ServerTransferEvent;
import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 登录侧流程: 标记基岩玩家 -> 免密或表单登录 -> 签发票据 -> 把客户端 transfer 到游戏侧 Geyser。
 * <p>
 * 本类只在 role=login 时被创建; 票据只在登录侧签发, 游戏侧不写 cookie、不重开表单。
 *
 * @author Apleax
 */
final class LoginFlow {
    static final String FORM_TITLE = "登录";
    static final String FORM_HINT = "输入邮箱与密码后提交";
    static final String FORM_CLOSE_WARNING = "关闭登录窗口将退出服务器";
    /** 双因素第二步表单文案(严格按契约, 不自创其它提示) */
    static final String TWO_FACTOR_FORM_TITLE = "双因素验证";
    static final String TWO_FACTOR_CODE_LABEL = "动态码";
    static final String TWO_FACTOR_CODE_PLACEHOLDER = "输入验证器中的 6 位数字";
    /** 第二步本地挑战已过期或待验证状态已丢失时的提示 */
    static final String TWO_FACTOR_EXPIRED_MESSAGE = "验证已过期，请重新输入邮箱和密码登录";
    /** ALogin 不可用(网络/服务端故障)时给玩家的提示 */
    private static final String SERVICE_UNAVAILABLE = "登录服务暂不可用，请稍后重试";
    private static final String EMPTY_FIELDS = "邮箱和密码不能为空";
    /**
     * XUID 补绑用的共享守护线程池（每次补绑会占用 socket 数秒）
     */
    private static final ExecutorService BIND_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "ALogin-BedrockBind");
        thread.setDaemon(true);
        return thread;
    });

    private final Settings settings;
    private final ExtensionLogger logger;
    private final ALoginClient client;
    /**
     * 每连接待验证的双因素挑战: 只在内存, 成功/过期/冷却/关闭表单/重新加入/断线即清理; 不写日志
     */
    private final Map<GeyserConnection, TwoFactorGate.Pending> pendingTwoFactor = new ConcurrentHashMap<>();

    LoginFlow(Settings settings, ExtensionLogger logger) {
        this.settings = settings;
        this.logger = logger;
        this.client = new ALoginClient(settings.aloginUrl(), settings.aloginHeader(), logger);
    }

    /**
     * 玩家刚连上登录侧 Geyser: 先让登录服知道这是基岩版, 再走免密或表单
     */
    void onSessionJoin(SessionJoinEvent event) {
        GeyserConnection connection = event.connection();
        pendingTwoFactor.remove(connection);
        markBedrock(connection);
        String xuid = connection.xuid();
        if (xuid == null || xuid.isBlank()) {
            logger.error("Missing the XUID of " + connection.bedrockUsername()
                    + ", unable to hand the session over to the game side");
            return;
        }
        if (settings.xuidAutologin() && autoLogin(connection, xuid)) return;
        if (settings.formLogin()) {
            openForm(connection, null, null);
        }
    }

    /**
     * 下游(登录服)把玩家 transfer 到游戏服时, 把基岩客户端指向游戏侧 Geyser 的基岩地址。
     * 本监听器只改 transfer 的目标地址, 不写票据: 没走过表单/免密登录的会话到游戏侧会因无票据被踢。
     */
    void onServerTransfer(ServerTransferEvent event) {
        Settings.HostPort destination = destination();
        if (destination == null) {
            logger.error("'bedrock-address' is not set, left the transfer of "
                    + event.connection().bedrockUsername() + " untouched");
            return;
        }
        event.bedrockHost(destination.host());
        event.bedrockPort(destination.port());
        logger.debug("Pointed the bedrock transfer of " + event.connection().bedrockUsername()
                + " to " + destination);
    }

    /**
     * 登录服命令由服务端提供, 用于把该玩家标记为基岩版(不再收到链接/指令提示)
     */
    private void markBedrock(GeyserConnection connection) {
        String command = settings.bedrockMarkCommand();
        if (command.isBlank()) return;
        connection.sendCommand(command);
    }

    /**
     * 已绑定 XUID 的免密交接: AutoLogin 换 token -> 签发票据 -> transfer
     *
     * @return true 表示已发起交接(不再弹表单)
     */
    private boolean autoLogin(GeyserConnection connection, String xuid) {
        ALoginClient.Result result = client.autoLoginByXuid(xuid, connection.bedrockUsername());
        if (!result.success()) {
            logger.debug("XUID " + xuid + " 免密登录不可用(" + result.message() + "), 回落到表单登录");
            return false;
        }
        if (!handoff(xuid, result.token())) {
            return false;
        }
        transferToGame(connection);
        return true;
    }

    /**
     * 弹登录表单; hint 为空时显示默认提示, 有错误时替换掉默认提示(关闭提示始终保留)
     */
    private void openForm(GeyserConnection connection, String email, String hint) {
        CustomForm.Builder builder = CustomForm.builder()
                .title(FORM_TITLE)
                .input("邮箱", "输入邮箱", email != null ? email : "")
                .input("密码", "输入密码")
                .label(hint != null ? hint : FORM_HINT)
                .label(FORM_CLOSE_WARNING);
        builder.validResultHandler((form, response) -> login(connection, response.asInput(0), response.asInput(1)));
        builder.invalidResultHandler(result -> logger.warning("The login form of " + connection.bedrockUsername()
                + " got an invalid response (" + result.errorMessage() + "), at component " + result.componentIndex()));
        builder.closedResultHandler(() -> closeForm(connection));
        connection.sendForm(builder.build());
    }

    /**
     * 双因素第二步表单(只有一个动态码输入项, 复用关闭提示); hint 为服务端描述, 无错误时不追加提示
     */
    private void openTwoFactorForm(GeyserConnection connection, String hint) {
        CustomForm.Builder builder = CustomForm.builder()
                .title(TWO_FACTOR_FORM_TITLE)
                .input(TWO_FACTOR_CODE_LABEL, TWO_FACTOR_CODE_PLACEHOLDER);
        if (hint != null && !hint.isBlank()) builder.label(hint);
        builder.label(FORM_CLOSE_WARNING);
        builder.validResultHandler((form, response) -> verifyTwoFactor(connection, response.asInput(0)));
        builder.invalidResultHandler(result -> logger.warning("The two-factor form of " + connection.bedrockUsername()
                + " got an invalid response (" + result.errorMessage() + "), at component " + result.componentIndex()));
        builder.closedResultHandler(() -> {
            pendingTwoFactor.remove(connection);
            closeForm(connection);
        });
        connection.sendForm(builder.build());
    }

    /**
     * 玩家关闭表单: 让登录服把人踢掉, 不重开表单
     */
    private void closeForm(GeyserConnection connection) {
        String command = settings.formCloseCommand();
        logger.debug("The login form of " + connection.bedrockUsername() + " was closed; running '" + command + "'");
        if (command.isBlank()) return;
        connection.sendCommand(command);
    }

    /**
     * 登录表单回调: 校验输入 -> ALogin 登录 -> (开启 2FA 则进入第二步) -> 签发票据 -> 补绑 XUID + transfer;
     * 任一环节失败重开账号密码表单并提示
     */
    private void login(GeyserConnection connection, String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            pendingTwoFactor.remove(connection);
            openForm(connection, email, EMPTY_FIELDS);
            return;
        }
        String trimmedEmail = email.trim();
        ALoginClient.Result result = client.login(trimmedEmail, password);
        if (result.twoFactorRequired()) {
            pendingTwoFactor.put(connection, new TwoFactorGate.Pending(trimmedEmail, result.challengeToken(),
                    result.expiresAt()));
            openTwoFactorForm(connection, null);
            return;
        }
        if (!result.success()) {
            pendingTwoFactor.remove(connection);
            openForm(connection, trimmedEmail, result.message());
            return;
        }
        pendingTwoFactor.remove(connection);
        completeLogin(connection, result.token(), trimmedEmail);
    }

    /**
     * 双因素第二步回调: 只在待验证状态仍有效时调用验证接口, 按服务端业务码与本地过期时间分流
     */
    private void verifyTwoFactor(GeyserConnection connection, String code) {
        TwoFactorGate.Pending pending = pendingTwoFactor.get(connection);
        if (pending == null) {
            openForm(connection, null, TWO_FACTOR_EXPIRED_MESSAGE);
            return;
        }
        if (code == null || code.isBlank()) {
            TwoFactorGate.Next next = TwoFactorGate.onBlankCode(pending, System.currentTimeMillis());
            if (next == TwoFactorGate.Next.RESTART_LOGIN_EXPIRED) {
                if (pendingTwoFactor.remove(connection, pending)) {
                    openForm(connection, pending.email(), TWO_FACTOR_EXPIRED_MESSAGE);
                }
            } else if (pendingTwoFactor.get(connection) == pending) {
                openTwoFactorForm(connection, null);
            }
            return;
        }
        ALoginClient.Result result = client.verifyTwoFactor(pending.challengeToken(), code);
        TwoFactorGate.Next next = TwoFactorGate.onVerifyResult(result, pending, System.currentTimeMillis());
        switch (next) {
            case SUCCEED -> {
                // 期间已断线/已被新登录替换则不再收尾, 避免把旧挑战的 token 交接出去
                if (pendingTwoFactor.remove(connection, pending)) {
                    completeLogin(connection, result.token(), pending.email());
                }
            }
            case RETRY_TWO_FACTOR -> {
                if (pendingTwoFactor.get(connection) == pending) openTwoFactorForm(connection, result.message());
            }
            case RESTART_LOGIN_EXPIRED -> {
                if (pendingTwoFactor.remove(connection, pending)) {
                    openForm(connection, pending.email(), TWO_FACTOR_EXPIRED_MESSAGE);
                }
            }
            case RESTART_LOGIN -> {
                if (pendingTwoFactor.remove(connection, pending)) {
                    openForm(connection, pending.email(), result.message());
                }
            }
        }
    }

    /**
     * 密码或双因素验证通过后的统一收尾: 校验 XUID -> 签发票据 -> 补绑 XUID + transfer
     */
    private void completeLogin(GeyserConnection connection, String token, String email) {
        String xuid = connection.xuid();
        if (xuid == null || xuid.isBlank()) {
            logger.error("Missing the XUID of " + connection.bedrockUsername()
                    + ", unable to issue the login handoff");
            openForm(connection, email, SERVICE_UNAVAILABLE);
            return;
        }
        if (!handoff(xuid, token)) {
            openForm(connection, email, SERVICE_UNAVAILABLE);
            return;
        }
        // 补绑走后台线程: 一次 HTTP 往返最长 3s 连接 + 5s 响应, 不能卡住 Geyser 事件线程
        bindXuidAsync(token, xuid, connection.bedrockUsername());
        transferToGame(connection);
    }

    /**
     * 断线清理: 丢弃该连接未完成的动态码验证状态
     */
    void onSessionDisconnect(SessionDisconnectEvent event) {
        pendingTwoFactor.remove(event.connection());
    }

    /**
     * 签发票据(同步, 短超时): 失败时不 transfer, 由调用方回落到表单
     */
    private boolean handoff(String xuid, String token) {
        boolean issued = client.handoff(xuid, token, settings.serverId());
        if (issued) {
            logger.info("基岩版登录交接已签发: " + xuid + " serverId=" + settings.serverId());
        } else {
            logger.warning("基岩版登录交接签发失败: " + xuid + " serverId=" + settings.serverId());
        }
        return issued;
    }

    /**
     * 把基岩客户端转到游戏侧 Geyser 的基岩地址
     */
    private void transferToGame(GeyserConnection connection) {
        Settings.HostPort destination = destination();
        if (destination == null) {
            logger.error("No bedrock address configured, unable to transfer " + connection.bedrockUsername());
            return;
        }
        if (connection.transfer(destination.host(), destination.port())) {
            logger.info("Player " + connection.bedrockUsername() + " transferring to " + destination);
        } else {
            logger.warning("Failed to transfer " + connection.bedrockUsername() + " to " + destination);
        }
    }

    /**
     * 客户端要被转到的基岩地址: 只认 bedrock-address。
     * transfer-target 是旧版的 Java 目标，不能当基岩地址用（Settings 已要求 login 侧必填 bedrock-address）。
     */
    private Settings.HostPort destination() {
        return settings.bedrockAddress();
    }

    /**
     * 异步补绑 XUID, 失败只记日志、不阻断交接
     */
    private void bindXuidAsync(String token, String xuid, String name) {
        if (!settings.xuidAutologin()) return;
        BIND_EXECUTOR.submit(() -> {
            try {
                client.bindXuid(token, xuid, name);
            } catch (RuntimeException e) {
                logger.warning("XUID 绑定调用异常(" + name + "): " + e.getMessage());
            }
        });
    }
}
