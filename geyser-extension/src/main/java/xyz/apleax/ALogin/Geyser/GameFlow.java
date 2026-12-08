package xyz.apleax.ALogin.Geyser;

import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.event.bedrock.SessionInitializeEvent;
import org.geysermc.geyser.api.event.bedrock.SessionLoginEvent;
import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 游戏侧流程: 消费登录侧签发的票据, 把 token 注入 alogin cookie 交给下游代理(Velocity fork)。
 * <p>
 * 本类只在 role=game 时被创建; 不弹表单、不调 AutoLogin、不读 xuid-autologin。
 *
 * @author Apleax
 */
final class GameFlow {
    /** 票据不存在/已过期/等待超时, 给玩家的提示(逐字见契约) */
    static final String EXPIRED_MESSAGE = "登录状态已过期，请重新连接服务器后再试";
    /** self-transfer 转回来时暂存 token 的最长存活时间, 与票据 TTL 对齐 */
    private static final long TRANSFER_TOKEN_TTL_MILLIS = 60_000L;
    /**
     * 票据消费用的共享守护线程池（HTTP 调用会阻塞 1.5s 级）
     */
    private static final ExecutorService CONSUME_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "ALogin-BedrockHandoff");
        thread.setDaemon(true);
        return thread;
    });

    private final Settings settings;
    private final ExtensionLogger logger;
    private final ALoginClient client;
    /**
     * 每个会话一次票据消费: xuid -> 消费结果
     */
    private final Map<String, CompletableFuture<String>> pendingHandoffs = new ConcurrentHashMap<>();
    /**
     * self-transfer 转回本 Geyser 的会话暂存的 token
     */
    private final Map<String, PendingToken> transferTokens = new ConcurrentHashMap<>();

    GameFlow(Settings settings, ExtensionLogger logger) {
        this.settings = settings;
        this.logger = logger;
        this.client = new ALoginClient(settings.aloginUrl(), settings.aloginHeader(), logger);
    }

    /**
     * 会话初始化: 异步消费票据, 结果交给 SessionLogin 等待
     */
    void onSessionInitialize(SessionInitializeEvent event) {
        GeyserConnection connection = event.connection();
        String xuid = xuidOf(connection);
        if (xuid == null) return;
        PendingToken pending = transferTokens.get(xuid);
        if (pending != null) {
            if (pending.isExpired()) {
                transferTokens.remove(xuid);
            } else {
                // 这是 self-transfer 转回来的会话, token 已在本进程, 不能再去消费一次(一次性票据)
                logger.debug("Session of " + connection.bedrockUsername() + " is reconnecting, reusing the cached token");
                return;
            }
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        if (pendingHandoffs.putIfAbsent(xuid, future) != null) return;
        CONSUME_EXECUTOR.submit(() -> {
            String token = null;
            try {
                token = client.consumeHandoff(xuid, settings.serverId());
            } catch (RuntimeException e) {
                logger.warning("消费基岩版登录交接异常(" + connection.bedrockUsername() + "): " + e.getMessage());
            }
            future.complete(token);
        });
    }

    /**
     * 登录: 等票据消费结果(direct), 或先转回本 Geyser 再在重连时注入(self-transfer)
     */
    void onSessionLogin(SessionLoginEvent event) {
        GeyserConnection connection = event.connection();
        String xuid = xuidOf(connection);
        if (xuid == null) {
            logger.warning("Missing the XUID of " + connection.bedrockUsername() + ", cancelled the login");
            event.setCancelled(true, EXPIRED_MESSAGE);
            return;
        }
        PendingToken pending = transferTokens.remove(xuid);
        String token = pending != null && !pending.isExpired() ? pending.token() : null;
        boolean reconnected = token != null;
        if (!reconnected) {
            CompletableFuture<String> future = pendingHandoffs.remove(xuid);
            token = await(future);
        }
        if (token == null || token.isBlank()) {
            logger.warning("基岩版登录交接未命中: " + connection.bedrockUsername() + ", 取消登录");
            event.setCancelled(true, EXPIRED_MESSAGE);
            return;
        }
        if (!reconnected && settings.gameMode() == Settings.GameMode.SELF_TRANSFER) {
            selfTransfer(connection, event, xuid, token);
            return;
        }
        event.cookies(Map.of(settings.cookieKey() + ":token", token.getBytes(StandardCharsets.UTF_8)));
        event.transferring(true);
        logger.info("基岩版登录交接已消费: " + connection.bedrockUsername() + ", 已注入 " + settings.cookieKey()
                + ":token");
    }

    /**
     * self-transfer: 先让客户端重连回本 Geyser, 下一次登录时再注入 cookie
     */
    private void selfTransfer(GeyserConnection connection, SessionLoginEvent event, String xuid, String token) {
        String joinAddress;
        int joinPort;
        try {
            joinAddress = connection.joinAddress();
            joinPort = connection.joinPort();
        } catch (RuntimeException e) {
            logger.warning("Unable to resolve the join address of " + connection.bedrockUsername()
                    + ", cancelled the login: " + e.getMessage());
            event.setCancelled(true, EXPIRED_MESSAGE);
            return;
        }
        transferTokens.put(xuid, new PendingToken(token, System.currentTimeMillis() + TRANSFER_TOKEN_TTL_MILLIS));
        transferTokens.values().removeIf(PendingToken::isExpired);
        if (!connection.transfer(joinAddress, joinPort)) {
            transferTokens.remove(xuid);
            logger.warning("Failed to transfer " + connection.bedrockUsername() + " back to " + joinAddress + ":"
                    + joinPort + ", cancelled the login");
            event.setCancelled(true, EXPIRED_MESSAGE);
            return;
        }
        // 只发 Bedrock TransferPacket, 不再 setCancelled: 取消登录会向客户端发 Disconnect,
        // 可能与 transfer 包竞争并把玩家直接踢下线。让客户端先处理 transfer, 重连后的
        // SessionLogin 再用暂存的 token 注入 cookie。
        logger.info("基岩版登录交接已消费: " + connection.bedrockUsername() + ", 转回本 Geyser 重新登录");
    }

    /**
     * 断线清理: 丢弃未完成的消费任务与过期 token
     */
    void onSessionDisconnect(SessionDisconnectEvent event) {
        String xuid = xuidOf(event.connection());
        if (xuid == null) return;
        CompletableFuture<String> future = pendingHandoffs.remove(xuid);
        if (future != null) future.cancel(true);
        transferTokens.values().removeIf(PendingToken::isExpired);
    }

    /**
     * 等票据消费结果, 最多 consume-timeout-ms
     */
    private String await(CompletableFuture<String> future) {
        if (future == null) return null;
        try {
            return future.get(settings.consumeTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            logger.warning("基岩版登录交接未命中: 等待超过 " + settings.consumeTimeoutMillis() + "ms");
            future.cancel(true);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            logger.warning("基岩版登录交接未命中: " + e.getCause());
            return null;
        }
    }

    private static String xuidOf(GeyserConnection connection) {
        String xuid = connection.xuid();
        return xuid == null || xuid.isBlank() ? null : xuid;
    }

    /**
     * self-transfer 暂存的 token
     */
    private record PendingToken(String token, long expiresAt) {
        boolean isExpired() {
            return System.currentTimeMillis() > expiresAt;
        }
    }
}
