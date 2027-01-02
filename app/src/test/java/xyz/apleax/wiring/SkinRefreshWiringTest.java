package xyz.apleax.wiring;

import org.junit.jupiter.api.Test;
import org.noear.solon.Solon;
import org.noear.solon.core.AppContext;
import xyz.apleax.ALogin.Service.Agent.SkinRefreshBroadcaster;
import xyz.apleax.ALogin.Service.Agent.SkinRefreshScheduler;
import xyz.apleax.ALogin.Service.User.SkinPropertiesService;
import xyz.apleax.ALogin.WebSocket.AgentChannel;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Solon 真实装配：AgentChannel 按接口类型注入 SkinRefreshScheduler，避免只在单测里成功。
 */
class SkinRefreshWiringTest {

    @Test
    void schedulerReceivesAgentChannelAsBroadcaster() throws Exception {
        Solon.start(Bootstrap.class, app -> {
            app.enableHttp(false);
            AppContext context = app.context();
            context.wrapAndPut(SkinPropertiesService.class, new SkinPropertiesService(null));
            context.beanMake(AgentChannel.class);
            context.beanMake(SkinRefreshScheduler.class);
        });
        try {
            AgentChannel channel = Solon.context().getBean(AgentChannel.class);
            SkinRefreshScheduler scheduler = Solon.context().getBean(SkinRefreshScheduler.class);
            SkinRefreshBroadcaster broadcaster = Solon.context().getBean(SkinRefreshBroadcaster.class);
            assertNotNull(scheduler, "调度器应由 Solon 创建");
            assertNotNull(channel, "广播通道应由 Solon 创建");
            assertNotNull(broadcaster, "AgentChannel 应按 SkinRefreshBroadcaster 接口注册");
            assertSame(channel, broadcaster, "接口注入必须解析到同一个通道单例");
            Field field = SkinRefreshScheduler.class.getDeclaredField("broadcaster");
            field.setAccessible(true);
            assertSame(channel, field.get(scheduler), "调度器注入的广播器必须是同一个 AgentChannel");
        } finally {
            Solon.stopBlock(false, 0);
        }
    }

    private static final class Bootstrap {
    }
}
