package xyz.apleax.ALogin.Geyser;

import org.geysermc.event.PostOrder;
import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.event.bedrock.SessionInitializeEvent;
import org.geysermc.geyser.api.event.bedrock.SessionJoinEvent;
import org.geysermc.geyser.api.event.bedrock.SessionLoginEvent;
import org.geysermc.geyser.api.event.java.ServerTransferEvent;
import org.geysermc.geyser.api.extension.Extension;

/**
 * ALogin 基岩版登录扩展: 按 role.txt 引导, 分登录侧/游戏侧两条互斥的流程。
 * <p>
 * role.txt 缺失时只生成模板并等待重启, 两个角色的流程都不注册(对应字段全空), 因此不会出现用错角色的情况。
 *
 * @author Apleax
 */
public class ALoginTransferExtension implements Extension {
    private volatile boolean bootstrapped;
    private volatile LoginFlow loginFlow;
    private volatile GameFlow gameFlow;

    /**
     * 下游发出的 transfer: 登录侧把它指向游戏侧 Geyser 的基岩地址。
     * 用 LAST 覆盖 Geyser-ViaProxy 自带的同名监听器。
     */
    @Subscribe(postOrder = PostOrder.LAST)
    public void onServerTransfer(ServerTransferEvent event) {
        LoginFlow flow = loginFlow();
        if (flow == null) return;
        guard("handle ServerTransferEvent", () -> flow.onServerTransfer(event));
    }

    /**
     * 登录侧: 玩家加入后标记基岩版并按需弹表单/走免密
     */
    @Subscribe(postOrder = PostOrder.FIRST)
    public void onSessionJoin(SessionJoinEvent event) {
        LoginFlow flow = loginFlow();
        if (flow == null) return;
        guard("handle SessionJoinEvent", () -> flow.onSessionJoin(event));
    }

    /**
     * 游戏侧: 会话初始化时异步消费票据
     */
    @Subscribe
    public void onSessionInitialize(SessionInitializeEvent event) {
        GameFlow flow = gameFlow();
        if (flow == null) return;
        guard("handle SessionInitializeEvent", () -> flow.onSessionInitialize(event));
    }

    /**
     * 游戏侧: 登录时等待票据结果并注入 cookie
     */
    @Subscribe(ignoreCancelled = true)
    public void onSessionLogin(SessionLoginEvent event) {
        GameFlow flow = gameFlow();
        if (flow == null) return;
        guard("handle SessionLoginEvent", () -> flow.onSessionLogin(event));
    }

    /**
     * 断线清理: 登录侧丢弃该连接未完成的动态码验证状态, 游戏侧清理未完成的票据消费
     */
    @Subscribe
    public void onSessionDisconnect(SessionDisconnectEvent event) {
        LoginFlow loginFlow = loginFlow();
        if (loginFlow != null) {
            guard("handle SessionDisconnectEvent", () -> loginFlow.onSessionDisconnect(event));
            return;
        }
        GameFlow flow = gameFlow();
        if (flow == null) return;
        guard("handle SessionDisconnectEvent", () -> flow.onSessionDisconnect(event));
    }

    /**
     * 按 role.txt + 对应角色的配置装配流程; 只在首次事件里执行一次, 角色变化需要重启 Geyser
     */
    private synchronized void bootstrap() {
        if (bootstrapped) return;
        bootstrapped = true;
        try {
            Role role = RoleBootstrap.load(dataFolder(), logger());
            if (role == null) return;
            Settings settings = Settings.load(dataFolder(), role, logger());
            if (settings == null) return;
            if (role == Role.LOGIN) {
                loginFlow = new LoginFlow(settings, logger());
            } else {
                gameFlow = new GameFlow(settings, logger());
            }
            logger().info("ALogin Geyser extension is running as role=" + role.value());
        } catch (RuntimeException e) {
            logger().error("Failed to initialize the ALogin Geyser extension", e);
        }
    }

    private LoginFlow loginFlow() {
        bootstrap();
        return loginFlow;
    }

    private GameFlow gameFlow() {
        bootstrap();
        return gameFlow;
    }

    /**
     * 事件回调不能把异常抛回 Geyser 的事件总线, 否则会影响其它监听器
     */
    private void guard(String action, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            logger().error("ALogin Geyser extension failed to " + action, e);
        }
    }
}
