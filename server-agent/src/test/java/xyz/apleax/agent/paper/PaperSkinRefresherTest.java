package xyz.apleax.agent.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import xyz.apleax.agent.SkinRefresh;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Paper 侧属性替换与玩家提示逻辑；用动态代理桩替代 Bukkit 玩家，不依赖运行中的服务器
 *
 * @author Apleax
 */
class PaperSkinRefresherTest {
    private static final String FAILURE_MESSAGE = "皮肤动态刷新失败，重新进入服务器以刷新皮肤";
    private static final SkinRefresh REFRESH = new SkinRefresh(
            UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5"), "new-value", "new-signature");

    private final List<RuntimeException> errors = new ArrayList<>();

    private boolean refresh(PlayerStub stub) {
        return PaperSkinRefresher.refresh(stub == null ? null : stub.player(), REFRESH, errors::add);
    }

    @Test
    void replacesTexturesAndKeepsOtherPropertiesInOrder() {
        ProfileProperty other = new ProfileProperty("other", "other-value", "other-signature");
        ProfileProperty oldTextures = new ProfileProperty("textures", "old-value", "old-signature");
        ProfileProperty tail = new ProfileProperty("tail", "tail-value", null);
        List<ProfileProperty> existing = new ArrayList<>(List.of(other, oldTextures, tail));

        List<ProfileProperty> result = new ArrayList<>(PaperSkinRefresher.replaceTextures(existing, REFRESH));

        assertEquals(3, result.size());
        assertSame(other, result.get(0));
        assertTexture(result.get(1));
        assertSame(tail, result.get(2));
        assertEquals(List.of(other, oldTextures, tail), existing);
    }

    @Test
    void appendsTexturesWhenAbsent() {
        ProfileProperty other = new ProfileProperty("other", "other-value", "other-signature");

        List<ProfileProperty> result = new ArrayList<>(PaperSkinRefresher.replaceTextures(List.of(other), REFRESH));

        assertEquals(2, result.size());
        assertSame(other, result.get(0));
        assertTexture(result.get(1));
    }

    @Test
    void collapsesDuplicateTexturesIntoOne() {
        ProfileProperty first = new ProfileProperty("textures", "old-1", "old-sig-1");
        ProfileProperty other = new ProfileProperty("other", "other-value", "other-signature");
        ProfileProperty second = new ProfileProperty("textures", "old-2", "old-sig-2");
        List<ProfileProperty> existing = List.of(first, other, second);

        List<ProfileProperty> result = new ArrayList<>(PaperSkinRefresher.replaceTextures(existing, REFRESH));

        assertEquals(2, result.size());
        assertTexture(result.get(0));
        assertSame(other, result.get(1));
        assertEquals(List.of(first, other, second), existing);
        assertSame(first, existing.get(0));
        assertSame(second, existing.get(2));
    }

    @Test
    void refreshUpdatesProfileAndSendsHealthUpdateWithoutMessage() {
        PlayerStub stub = new PlayerStub(
                new ProfileProperty("textures", "old-value", "old-signature"),
                new ProfileProperty("other", "other-value", "other-signature"));

        boolean refreshed = refresh(stub);

        assertTrue(refreshed);
        assertTrue(stub.profileRequested);
        assertSame(stub.profile, stub.receivedProfile);
        assertEquals(2, stub.properties.size());
        assertEquals(1, stub.properties.stream().filter(p -> "textures".equals(p.getName())).count());
        assertTexture(stub.properties.stream()
                .filter(p -> "textures".equals(p.getName())).findFirst().orElseThrow());
        assertTrue(stub.properties.contains(new ProfileProperty("other", "other-value", "other-signature")));
        assertEquals(1, stub.healthUpdates);
        assertTrue(stub.messages.isEmpty());
        assertTrue(errors.isEmpty());
    }

    @Test
    void refreshIgnoresMissingPlayer() {
        assertFalse(refresh(null));
        assertTrue(errors.isEmpty());
    }

    @Test
    void refreshSkipsOfflinePlayerSilently() {
        PlayerStub stub = new PlayerStub(new ProfileProperty("textures", "old-value", "old-signature"));
        stub.online = false;

        assertFalse(refresh(stub));
        assertFalse(stub.profileRequested);
        assertNull(stub.receivedProfile);
        assertEquals(0, stub.healthUpdates);
        assertTrue(stub.messages.isEmpty());
        assertTrue(errors.isEmpty());
    }

    @Test
    void refreshNotifiesWhenProfileMissing() {
        PlayerStub stub = new PlayerStub();
        stub.nullProfile = true;

        assertFalse(refresh(stub));
        assertEquals(List.of(FAILURE_MESSAGE), stub.messages);
        assertEquals(0, stub.healthUpdates);
        assertTrue(errors.isEmpty());
    }

    @Test
    void refreshNotifiesOnlinePlayerWhenProfileUpdateThrows() {
        PlayerStub stub = new PlayerStub(new ProfileProperty("textures", "old-value", "old-signature"));
        stub.throwOnSetProfile = true;

        assertFalse(refresh(stub));
        assertSame(stub.profile, stub.receivedProfile);
        assertEquals(List.of(FAILURE_MESSAGE), stub.messages);
        assertEquals(0, stub.healthUpdates);
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).getMessage().contains("SECRET-TEXTURE-VALUE"));
    }

    @Test
    void refreshNotifiesOnlinePlayerWhenProfileLookupThrows() {
        PlayerStub stub = new PlayerStub();
        stub.throwOnGetProfile = true;

        assertFalse(refresh(stub));
        assertNull(stub.receivedProfile);
        assertEquals(List.of(FAILURE_MESSAGE), stub.messages);
        assertEquals(0, stub.healthUpdates);
        assertEquals(1, errors.size());
    }

    @Test
    void refreshSkipsFailureMessageWhenPlayerWentOffline() {
        PlayerStub stub = new PlayerStub(new ProfileProperty("textures", "old-value", "old-signature"));
        stub.throwOnSetProfile = true;
        stub.offlineAfterSetProfileThrows = true;

        assertFalse(refresh(stub));
        assertTrue(stub.messages.isEmpty());
        assertEquals(0, stub.healthUpdates);
        assertEquals(1, errors.size());
    }

    @Test
    void refreshIgnoresHealthUpdateFailure() {
        PlayerStub stub = new PlayerStub(new ProfileProperty("textures", "old-value", "old-signature"));
        stub.throwOnHealthUpdate = true;

        assertTrue(refresh(stub));
        assertSame(stub.profile, stub.receivedProfile);
        assertEquals(1, stub.healthUpdates);
        assertTrue(stub.messages.isEmpty());
        assertEquals(1, errors.size());
    }

    @Test
    void refreshSwallowsFailureMessageException() {
        PlayerStub stub = new PlayerStub(new ProfileProperty("textures", "old-value", "old-signature"));
        stub.throwOnSetProfile = true;
        stub.throwOnSendMessage = true;

        boolean refreshed = assertDoesNotThrow(() -> refresh(stub));

        assertFalse(refreshed);
        assertEquals(List.of(FAILURE_MESSAGE), stub.messages);
        assertEquals(1, errors.size());
    }

    private static void assertTexture(ProfileProperty property) {
        assertEquals("textures", property.getName());
        assertEquals("new-value", property.getValue());
        assertEquals("new-signature", property.getSignature());
    }

    private static final class PlayerStub implements InvocationHandler {
        final UUID uuid = UUID.randomUUID();
        final Set<ProfileProperty> properties = new LinkedHashSet<>();
        final PlayerProfile profile;
        final List<String> messages = new ArrayList<>();
        boolean online = true;
        boolean throwOnGetProfile;
        boolean throwOnSetProfile;
        boolean throwOnHealthUpdate;
        boolean throwOnSendMessage;
        boolean offlineAfterSetProfileThrows;
        boolean nullProfile;
        boolean profileRequested;
        int healthUpdates;
        PlayerProfile receivedProfile;

        PlayerStub(ProfileProperty... initial) {
            properties.addAll(List.of(initial));
            profile = (PlayerProfile) Proxy.newProxyInstance(PlayerProfile.class.getClassLoader(),
                    new Class<?>[]{PlayerProfile.class}, new ProfileHandler());
        }

        Player player() {
            return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "isOnline":
                    return online;
                case "getUniqueId":
                    return uuid;
                case "getPlayerProfile":
                    profileRequested = true;
                    if (throwOnGetProfile) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    return nullProfile ? null : profile;
                case "setPlayerProfile":
                    receivedProfile = (PlayerProfile) args[0];
                    if (throwOnSetProfile) {
                        if (offlineAfterSetProfileThrows) online = false;
                        throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    }
                    return null;
                case "sendHealthUpdate":
                    healthUpdates++;
                    if (throwOnHealthUpdate) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    return null;
                case "sendMessage":
                    if (args.length == 1 && args[0] instanceof String message) messages.add(message);
                    if (throwOnSendMessage) throw new IllegalStateException("SECRET-TEXTURE-VALUE");
                    return null;
                default:
                    return identityOrDefault(proxy, method, args);
            }
        }

        private final class ProfileHandler implements InvocationHandler {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                switch (method.getName()) {
                    case "getProperties":
                        return new LinkedHashSet<>(properties);
                    case "setProperties":
                        @SuppressWarnings("unchecked")
                        Collection<ProfileProperty> replacement = (Collection<ProfileProperty>) args[0];
                        properties.clear();
                        properties.addAll(replacement);
                        return null;
                    case "getName":
                        return "Tester";
                    case "getId":
                    case "getUniqueId":
                        return uuid;
                    default:
                        return identityOrDefault(proxy, method, args);
                }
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
