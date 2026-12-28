package xyz.apleax.ALogin.Command;

import com.github.benmanes.caffeine.cache.LoadingCache;
import net.minestom.server.command.CommandManager;
import net.minestom.server.command.builder.Command;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.noear.solon.Solon;
import org.noear.solon.core.AppContext;
import xyz.apleax.ALogin.Service.Account.Argon2Gate;
import xyz.apleax.ALogin.Service.Account.LoginSessionCompleter;
import xyz.apleax.ALogin.Service.Account.LoginThrottleService;
import xyz.apleax.ALogin.Service.Account.PepperService;
import xyz.apleax.ALogin.Service.Account.PepperUpgradeWriter;
import xyz.apleax.ALogin.Service.Permission.PermissionService;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.TwoFactor.AccountLockGuard;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorService;
import xyz.apleax.ALogin.Util.BedrockPlayerRegistry;
import xyz.apleax.ALogin.Util.Encrypt.EncryptorSelector;
import xyz.apleax.ALogin.Util.Encrypt.PasswordEncryptor;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * 验证 Solon 真实扫描 Command 包时能创建 LoginCommand 与 CodeCommand 两个托管 bean：
 * CodeCommand 注入的是同一个 LoginCommand 单例，且两者能按 MinestomServerInit 的方式同时注册到命令管理器。
 * 依赖服务全部为 Mockito mock，不连数据库、不启动 Minestom 服务进程。
 */
class CommandBeanWiringTest {

    @BeforeAll
    static void startSolon() {
        Solon.start(LoginCommand.class, app -> {
            app.cfg().put("minestom.transfer", "127.0.0.1:25565");
            app.cfg().put("minestom.cookie-key", "test-cookie-key");
            AppContext context = app.context();
            context.wrapAndPut("AccountCache", mock(LoadingCache.class));
            context.wrapAndPut("AccountIndexCache", mock(LoadingCache.class));
            context.wrapAndPut("Algorithm", mock(PasswordEncryptor.class));
            context.wrapAndPut(EncryptorSelector.class, mock(EncryptorSelector.class));
            context.wrapAndPut(PepperService.class, mock(PepperService.class));
            context.wrapAndPut(Argon2Gate.class, mock(Argon2Gate.class));
            context.wrapAndPut(LoginThrottleService.class, mock(LoginThrottleService.class));
            context.wrapAndPut(PepperUpgradeWriter.class, mock(PepperUpgradeWriter.class));
            context.wrapAndPut(PremiumAssertionService.class, mock(PremiumAssertionService.class));
            context.wrapAndPut(PermissionService.class, mock(PermissionService.class));
            context.wrapAndPut(TwoFactorService.class, mock(TwoFactorService.class));
            context.wrapAndPut(AccountLockGuard.class, mock(AccountLockGuard.class));
            context.wrapAndPut(LoginSessionCompleter.class, mock(LoginSessionCompleter.class));
            context.wrapAndPut(BedrockPlayerRegistry.class, new BedrockPlayerRegistry());
        });
    }

    @AfterAll
    static void stopSolon() {
        if (Solon.app() != null) Solon.stopBlock(false, 0);
    }

    @Test
    void solonCreatesSingletonBeansAndBothCommandsRegister() throws Exception {
        AppContext context = Solon.context();
        LoginCommand login = context.getBean(LoginCommand.class);
        CodeCommand code = context.getBean(CodeCommand.class);

        assertNotNull(login, "LoginCommand 应由 Solon 创建");
        assertNotNull(code, "CodeCommand 应由 Solon 创建");
        assertEquals(1, context.getBeansOfType(LoginCommand.class).size(), "LoginCommand 只能有一个实例");
        assertEquals(1, context.getBeansOfType(CodeCommand.class).size(), "CodeCommand 只能有一个实例");

        Field field = CodeCommand.class.getDeclaredField("loginCommand");
        field.setAccessible(true);
        assertSame(login, field.get(code), "CodeCommand 必须注入同一个 LoginCommand bean");

        // 与 MinestomServerInit 相同的注册路径：把 Solon 中的 Command beans 全部注册到独立 CommandManager
        CommandManager manager = new CommandManager();
        for (Command command : context.getBeansOfType(Command.class)) {
            manager.register(command);
        }
        assertSame(login, manager.getCommand("login"));
        assertSame(login, manager.getCommand("l"));
        assertSame(code, manager.getCommand("code"));
        assertSame(code, manager.getCommand("c"));
    }
}
