package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.ISkinService;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkinPropertiesService：按 mcUuid 缓存读取 skin.properties、换肤后失效按新版本重载、无皮肤返回空列表。
 */
class SkinPropertiesServiceTest {
    private static final GameProfile.Property OLD_TEXTURE =
            new GameProfile.Property("textures", "old-value", "old-signature");
    private static final GameProfile.Property NEW_TEXTURE =
            new GameProfile.Property("textures", "new-value", "new-signature");

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), SkinPO.class);
    }

    @Test
    void cachesByUuidAndReloadsAfterInvalidate() {
        UUID mcUuid = UUID.randomUUID();
        AtomicReference<SkinPO> row = new AtomicReference<>(skinWith(OLD_TEXTURE));
        AtomicInteger loads = new AtomicInteger();
        SkinPropertiesService service = new SkinPropertiesService(skinService(row, loads));

        assertEquals(List.of(OLD_TEXTURE), service.get(mcUuid));
        assertEquals(1, loads.get());
        assertEquals(List.of(OLD_TEXTURE), service.get(mcUuid));
        assertEquals(1, loads.get(), "命中缓存时不得再查库");

        // 模拟换肤写库后调用 invalidate；旧版本缓存键不再可达，新读取必须重载
        row.set(skinWith(NEW_TEXTURE));
        service.invalidate(mcUuid);
        assertEquals(List.of(NEW_TEXTURE), service.get(mcUuid));
        assertEquals(2, loads.get());
        assertEquals(List.of(NEW_TEXTURE), service.get(mcUuid));
        assertEquals(2, loads.get());
    }

    @Test
    void missingSkinOrNullPropertiesYieldsEmptyList() {
        UUID mcUuid = UUID.randomUUID();
        AtomicInteger loads = new AtomicInteger();
        SkinPropertiesService service = new SkinPropertiesService(skinService(new AtomicReference<>(null), loads));

        assertTrue(service.get(mcUuid).isEmpty());
        assertEquals(1, loads.get());
        assertTrue(service.get(mcUuid).isEmpty());
        assertEquals(1, loads.get(), "空结果也缓存，避免无皮肤玩家反复查库");

        UUID nullPropsUuid = UUID.randomUUID();
        SkinPropertiesService nullProps = new SkinPropertiesService(
                skinService(new AtomicReference<>(skinWith(null)), new AtomicInteger()));
        assertTrue(nullProps.get(nullPropsUuid).isEmpty());
    }

    @Test
    void nullUuidReturnsEmptyWithoutQuerying() {
        AtomicInteger loads = new AtomicInteger();
        SkinPropertiesService service = new SkinPropertiesService(
                skinService(new AtomicReference<>(skinWith(OLD_TEXTURE)), loads));
        assertTrue(service.get(null).isEmpty());
        service.invalidate(null);
        assertEquals(0, loads.get());
    }

    private static SkinPO skinWith(GameProfile.Property property) {
        SkinPO po = new SkinPO();
        po.setProperties(property == null ? null : List.of(property));
        return po;
    }

    private static ISkinService skinService(AtomicReference<SkinPO> row, AtomicInteger loads) {
        return (ISkinService) Proxy.newProxyInstance(
                ISkinService.class.getClassLoader(), new Class<?>[]{ISkinService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOne" -> {
                        loads.incrementAndGet();
                        yield row.get();
                    }
                    case "toString" -> "FakeSkinService";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("测试夹具未实现: " + method.getName());
                });
    }
}
