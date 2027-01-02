package xyz.apleax.agent.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.Scheduler;
import com.velocitypowered.api.util.GameProfile;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import xyz.apleax.agent.SkinRefresh;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Velocity 侧属性替换、失败静默与调度切线程逻辑；用动态代理桩替代代理端，不依赖运行中的代理
 *
 * @author Apleax
 */
class VelocitySkinRefresherTest {
    private final List<RuntimeException> errors = new ArrayList<>();

    private static SkinRefresh refresh(UUID uuid) {
        return new SkinRefresh(uuid, "new-value", "new-signature");
    }

    @Test
    void replacesTexturesAndKeepsOtherPropertiesInOrder() {
        GameProfile.Property other = new GameProfile.Property("other", "other-value", "other-signature");
        GameProfile.Property oldTextures = new GameProfile.Property("textures", "old-value", "old-signature");
        GameProfile.Property tail = new GameProfile.Property("tail", "tail-value", "tail-signature");
        List<GameProfile.Property> existing = new ArrayList<>(List.of(other, oldTextures, tail));

        List<GameProfile.Property> result = VelocitySkinRefresher.replaceTextures(existing, refresh(UUID.randomUUID()));

        assertEquals(3, result.size());
        assertSame(other, result.get(0));
        assertTexture(result.get(1));
        assertSame(tail, result.get(2));
        assertEquals(List.of(other, oldTextures, tail), existing);
    }

    @Test
    void appendsTexturesWhenAbsent() {
        GameProfile.Property other = new GameProfile.Property("other", "other-value", "other-signature");

        List<GameProfile.Property> result = VelocitySkinRefresher.replaceTextures(
                List.of(other), refresh(UUID.randomUUID()));

        assertEquals(2, result.size());
        assertSame(other, result.get(0));
        assertTexture(result.get(1));
    }

    @Test
    void collapsesDuplicateTexturesIntoOne() {
        GameProfile.Property first = new GameProfile.Property("textures", "old-1", "old-sig-1");
        GameProfile.Property other = new GameProfile.Property("other", "other-value", "other-signature");
        GameProfile.Property second = new GameProfile.Property("textures", "old-2", "old-sig-2");
        List<GameProfile.Property> existing = List.of(first, other, second);

        List<GameProfile.Property> result = VelocitySkinRefresher.replaceTextures(existing, refresh(UUID.randomUUID()));

        assertEquals(2, result.size());
        assertTexture(result.get(0));
        assertSame(other, result.get(1));
        assertEquals(3, existing.size());
        assertSame(first, existing.get(0));
        assertSame(second, existing.get(2));
    }

    @Test
    void refreshAppliesPropertiesToOnlinePlayer() {
        UUID uuid = UUID.randomUUID();
        GameProfile.Property other = new GameProfile.Property("other", "other-value", "other-signature");
        PlayerStub stub = new PlayerStub(
                new GameProfile.Property("textures", "old-value", "old-signature"), other);
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), null);

        boolean refreshed = VelocitySkinRefresher.refresh(proxy, refresh(uuid), errors::add);

        assertTrue(refreshed);
        assertTrue(errors.isEmpty());
        assertEquals(1, stub.getCalls);
        assertEquals(1, stub.setCalls);
        assertEquals(2, stub.properties.size());
        assertTexture(stub.properties.get(0));
        assertSame(other, stub.properties.get(1));
        assertTrue(stub.messages.isEmpty());
    }

    @Test
    void refreshIsSilentWhenPlayerMissing() {
        UUID uuid = UUID.randomUUID();
        PlayerStub otherPlayer = new PlayerStub(new GameProfile.Property("textures", "old-value", "old-signature"));
        ProxyServer proxy = proxyServer(Map.of(UUID.randomUUID(), otherPlayer.player()), null);

        boolean refreshed = VelocitySkinRefresher.refresh(proxy, refresh(uuid), errors::add);

        assertFalse(refreshed);
        assertTrue(errors.isEmpty());
        assertEquals(0, otherPlayer.getCalls);
        assertEquals(0, otherPlayer.setCalls);
        assertTrue(otherPlayer.messages.isEmpty());
    }

    @Test
    void refreshReportsTechnicalErrorWhenUpdateThrows() {
        UUID uuid = UUID.randomUUID();
        PlayerStub stub = new PlayerStub(new GameProfile.Property("textures", "old-value", "old-signature"));
        stub.throwOnSet = true;
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), null);

        boolean refreshed = VelocitySkinRefresher.refresh(proxy, refresh(uuid), errors::add);

        assertFalse(refreshed);
        assertEquals(1, stub.setCalls);
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).getMessage().contains("SECRET-TEXTURE-VALUE"));
        assertTrue(stub.messages.isEmpty());
    }

    @Test
    void refreshReportsTechnicalErrorWhenReadThrows() {
        UUID uuid = UUID.randomUUID();
        PlayerStub stub = new PlayerStub(new GameProfile.Property("textures", "old-value", "old-signature"));
        stub.throwOnGet = true;
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), null);

        boolean refreshed = VelocitySkinRefresher.refresh(proxy, refresh(uuid), errors::add);

        assertFalse(refreshed);
        assertEquals(1, stub.getCalls);
        assertEquals(0, stub.setCalls);
        assertEquals(1, errors.size());
        assertTrue(stub.messages.isEmpty());
    }

    @Test
    void refreshReportsTechnicalErrorWhenLookupThrows() {
        ProxyServer proxy = (ProxyServer) Proxy.newProxyInstance(ProxyServer.class.getClassLoader(),
                new Class<?>[]{ProxyServer.class}, (p, method, args) -> {
                    if ("getPlayer".equals(method.getName())) {
                        throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    }
                    return defaultValue(method.getReturnType());
                });

        boolean refreshed = VelocitySkinRefresher.refresh(proxy, refresh(UUID.randomUUID()), errors::add);

        assertFalse(refreshed);
        assertEquals(1, errors.size());
    }

    @Test
    void platformDispatchesTaskThroughSchedulerInsteadOfRunningInline() {
        UUID uuid = UUID.randomUUID();
        GameProfile.Property other = new GameProfile.Property("other", "other-value", "other-signature");
        PlayerStub stub = new PlayerStub(
                new GameProfile.Property("textures", "old-value", "old-signature"), other);
        SchedulerStub schedulerStub = new SchedulerStub();
        List<String> warnings = new ArrayList<>();
        Object plugin = new Object();
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), schedulerStub.scheduler());
        VelocityPlatform platform = new VelocityPlatform(proxy, plugin, logger(warnings));

        platform.refreshSkin(refresh(uuid));

        assertEquals(1, schedulerStub.plugins.size());
        assertSame(plugin, schedulerStub.plugins.get(0));
        assertEquals(1, schedulerStub.tasks.size());
        assertEquals(1, schedulerStub.scheduleCalls);
        assertEquals(0, stub.getCalls);
        assertEquals(0, stub.setCalls);
        assertTrue(warnings.isEmpty());

        schedulerStub.tasks.get(0).run();

        assertEquals(1, stub.getCalls);
        assertEquals(1, stub.setCalls);
        assertEquals(2, stub.properties.size());
        assertTexture(stub.properties.get(0));
        assertSame(other, stub.properties.get(1));
        assertTrue(stub.messages.isEmpty());
        assertTrue(warnings.isEmpty());
    }

    @Test
    void platformLogsOnlyExceptionTypeWhenSchedulingFails() {
        UUID uuid = UUID.randomUUID();
        PlayerStub stub = new PlayerStub(new GameProfile.Property("textures", "old-value", "old-signature"));
        SchedulerStub schedulerStub = new SchedulerStub();
        schedulerStub.throwOnBuildTask = true;
        List<String> warnings = new ArrayList<>();
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), schedulerStub.scheduler());
        VelocityPlatform platform = new VelocityPlatform(proxy, new Object(), logger(warnings));

        assertDoesNotThrow(() -> platform.refreshSkin(refresh(uuid)));

        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("IllegalStateException"));
        assertFalse(warnings.get(0).contains("SECRET-TEXTURE-VALUE"));
        assertEquals(0, stub.setCalls);
        assertTrue(stub.messages.isEmpty());
    }

    @Test
    void platformTaskFailureIsSanitizedAndSilentToPlayer() {
        UUID uuid = UUID.randomUUID();
        PlayerStub stub = new PlayerStub(new GameProfile.Property("textures", "old-value", "old-signature"));
        stub.throwOnSet = true;
        SchedulerStub schedulerStub = new SchedulerStub();
        List<String> warnings = new ArrayList<>();
        ProxyServer proxy = proxyServer(Map.of(uuid, stub.player()), schedulerStub.scheduler());
        VelocityPlatform platform = new VelocityPlatform(proxy, new Object(), logger(warnings));

        platform.refreshSkin(refresh(uuid));
        assertEquals(1, schedulerStub.tasks.size());
        assertDoesNotThrow(() -> schedulerStub.tasks.get(0).run());

        assertEquals(1, stub.setCalls);
        assertTrue(stub.messages.isEmpty());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("IllegalStateException"));
        assertFalse(warnings.get(0).contains("SECRET-TEXTURE-VALUE"));
    }

    @Test
    void platformTaskIgnoresMissingPlayerSilently() {
        UUID uuid = UUID.randomUUID();
        SchedulerStub schedulerStub = new SchedulerStub();
        List<String> warnings = new ArrayList<>();
        ProxyServer proxy = proxyServer(Map.of(), schedulerStub.scheduler());
        VelocityPlatform platform = new VelocityPlatform(proxy, new Object(), logger(warnings));

        platform.refreshSkin(refresh(uuid));
        assertEquals(1, schedulerStub.tasks.size());
        assertDoesNotThrow(() -> schedulerStub.tasks.get(0).run());

        assertTrue(warnings.isEmpty());
    }

    private static void assertTexture(GameProfile.Property property) {
        assertEquals("textures", property.getName());
        assertEquals("new-value", property.getValue());
        assertEquals("new-signature", property.getSignature());
    }

    private static ProxyServer proxyServer(Map<UUID, Player> players, Scheduler scheduler) {
        return (ProxyServer) Proxy.newProxyInstance(ProxyServer.class.getClassLoader(),
                new Class<?>[]{ProxyServer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayer" -> args != null && args.length == 1 && args[0] instanceof UUID uuid
                            ? Optional.ofNullable(players.get(uuid)) : Optional.empty();
                    case "getScheduler" -> scheduler;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Logger logger(List<String> warnings) {
        return (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[]{Logger.class},
                (proxy, method, args) -> {
                    if ("warn".equals(method.getName())) warnings.add(Arrays.toString(args));
                    return defaultValue(method.getReturnType());
                });
    }

    private static final class PlayerStub implements InvocationHandler {
        final List<GameProfile.Property> properties = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        boolean throwOnGet;
        boolean throwOnSet;
        int getCalls;
        int setCalls;

        PlayerStub(GameProfile.Property... initial) {
            properties.addAll(List.of(initial));
        }

        Player player() {
            return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getGameProfileProperties":
                    getCalls++;
                    if (throwOnGet) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    return new ArrayList<>(properties);
                case "setGameProfileProperties":
                    setCalls++;
                    if (throwOnSet) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    @SuppressWarnings("unchecked")
                    List<GameProfile.Property> replacement = (List<GameProfile.Property>) args[0];
                    properties.clear();
                    properties.addAll(replacement);
                    return null;
                case "sendMessage":
                    if (args != null && args.length == 1 && args[0] instanceof String message) messages.add(message);
                    return null;
                default:
                    return identityOrDefault(proxy, method, args);
            }
        }
    }

    private static final class SchedulerStub implements InvocationHandler {
        final List<Runnable> tasks = new ArrayList<>();
        final List<Object> plugins = new ArrayList<>();
        int scheduleCalls;
        boolean throwOnBuildTask;
        private Object taskBuilder;

        Scheduler scheduler() {
            taskBuilder = Proxy.newProxyInstance(Scheduler.TaskBuilder.class.getClassLoader(),
                    new Class<?>[]{Scheduler.TaskBuilder.class}, this);
            return (Scheduler) Proxy.newProxyInstance(Scheduler.class.getClassLoader(),
                    new Class<?>[]{Scheduler.class}, (proxy, method, args) -> {
                        if ("buildTask".equals(method.getName()) && args != null && args.length == 2) {
                            if (throwOnBuildTask) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                            plugins.add(args[0]);
                            if (args[1] instanceof Runnable runnable) tasks.add(runnable);
                            return taskBuilder;
                        }
                        return defaultValue(method.getReturnType());
                    });
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "delay":
                case "repeat":
                case "clearDelay":
                case "clearRepeat":
                    return proxy;
                case "schedule":
                    scheduleCalls++;
                    return null;
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static Object identityOrDefault(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "toString" -> "Stub";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == (args == null || args.length == 0 ? null : args[0]);
            default -> defaultValue(method.getReturnType());
        };
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }
}
