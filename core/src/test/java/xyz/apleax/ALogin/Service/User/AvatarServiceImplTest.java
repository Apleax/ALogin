package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.Util.AvatarRenderer;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link AvatarServiceImpl} 取贴图的两条路径：优先用贴图列，贴图为空时补查原始皮肤现生成
 */
class AvatarServiceImplTest {
    private static final UUID MC_UUID = UUID.fromString("7026783d-c75e-3b2f-aa1b-30a8ba84c250");
    private static final int FACE_FILL = 0xFFE0AC69;
    private static final int HAT_FILL = 0xFF00FFFF;

    /**
     * 纯单元测试没有 Mapper 扫描，lambda 条件需要手动登记表信息
     */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), SkinPO.class);
    }

    @Test
    void usesStoredSheetInOneQuery() throws Exception {
        byte[] sheet = AvatarRenderer.buildSheet(syntheticSkin());
        AtomicInteger queries = new AtomicInteger();
        List<String> selects = new ArrayList<>();
        AvatarServiceImpl service = new AvatarServiceImpl(
                fakeSkinService(args -> {
                    queries.incrementAndGet();
                    selects.add(((LambdaQueryWrapper<?>) args[0]).getSqlSelect());
                    return skinWith(1L, null, sheet);
                }),
                unreachableProvider(), newCache(), new AvatarCacheState());

        byte[] png = service.avatar(MC_UUID.toString(), 128, true);

        assertEquals(1, queries.get(), "贴图已存在时不应再查原始皮肤");
        assertEquals(List.of("id,avatar"), selects, "只取 id 与贴图列，不拉原始皮肤");
        assertArrayEquals(AvatarRenderer.render(sheet, 128, true), png);
    }

    @Test
    void fallsBackToSkinImageWhenSheetMissing() throws Exception {
        byte[] skin = syntheticSkin();
        AtomicInteger queries = new AtomicInteger();
        List<String> selects = new ArrayList<>();
        AvatarServiceImpl service = new AvatarServiceImpl(
                fakeSkinService(args -> {
                    selects.add(((LambdaQueryWrapper<?>) args[0]).getSqlSelect());
                    return queries.incrementAndGet() == 1
                            ? skinWith(1L, null, null)
                            : skinWith(1L, skin, null);
                }),
                unreachableProvider(), newCache(), new AvatarCacheState());

        byte[] png = service.avatar(MC_UUID.toString(), 64, false);

        assertEquals(List.of("id,avatar", "skin_img"), selects, "贴图为空时才补查原始皮肤");
        assertArrayEquals(AvatarRenderer.render(AvatarRenderer.buildSheet(skin), 64, false), png);
    }

    @Test
    void rendersSameBytesOnSecondCallFromCache() throws Exception {
        byte[] sheet = AvatarRenderer.buildSheet(syntheticSkin());
        AtomicInteger queries = new AtomicInteger();
        AvatarServiceImpl service = new AvatarServiceImpl(
                fakeSkinService(args -> {
                    queries.incrementAndGet();
                    return skinWith(1L, null, sheet);
                }),
                unreachableProvider(), newCache(), new AvatarCacheState());

        byte[] first = service.avatar(MC_UUID.toString(), 96, false);
        byte[] second = service.avatar(MC_UUID.toString(), 96, false);

        assertEquals(1, queries.get(), "第二次应命中渲染缓存");
        assertArrayEquals(first, second);
    }

    @Test
    void invalidateBypassesNegativeMissCacheAndRendersNewSkinImmediately() throws Exception {
        byte[] skin = syntheticSkin();
        java.util.concurrent.atomic.AtomicReference<SkinPO> row = new java.util.concurrent.atomic.AtomicReference<>();
        AvatarServiceImpl service = new AvatarServiceImpl(
                fakeSkinService(args -> row.get()),
                new AvatarDefaultProvider(null) {
                    @Override
                    public byte[] load(int size) {
                        return new byte[]{(byte) 0x50, (byte) 0x4C, (byte) 0x41, (byte) 0x43, (byte) 0x45};
                    }
                }, newCache(), new AvatarCacheState());

        byte[] placeholder = service.avatar(MC_UUID.toString(), 64, false);
        assertEquals(5, placeholder.length, "无皮肤行时应返回默认占位图并写入负缓存");

        row.set(skinWith(1L, skin, null));
        service.invalidate(MC_UUID);
        byte[] rendered = service.avatar(MC_UUID.toString(), 64, false);

        assertArrayEquals(AvatarRenderer.render(AvatarRenderer.buildSheet(skin), 64, false), rendered);
    }

    @Test
    void invalidateFromAnotherServiceInstanceSharesNegativeCacheState() throws Exception {
        byte[] skin = syntheticSkin();
        java.util.concurrent.atomic.AtomicReference<SkinPO> row = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.function.Function<Object[], Object> getOne = args -> row.get();
        AvatarCacheState sharedState = new AvatarCacheState();
        AvatarDefaultProvider placeholder = new AvatarDefaultProvider(null) {
            @Override
            public byte[] load(int size) {
                return new byte[]{(byte) 0x50, (byte) 0x4C, (byte) 0x41, (byte) 0x43, (byte) 0x45};
            }
        };
        // 模拟运行时 Dami provider 与注入到 SkinLibraryServiceImpl 的 AvatarServiceImpl 为两份实例
        AvatarServiceImpl providerInstance = new AvatarServiceImpl(fakeSkinService(getOne), placeholder, newCache(), sharedState);
        AvatarServiceImpl injectedInstance = new AvatarServiceImpl(fakeSkinService(getOne), placeholder, newCache(), sharedState);

        assertEquals(5, providerInstance.avatar(MC_UUID.toString(), 64, false).length,
                "无皮肤时应先返回占位图并写入负缓存");
        row.set(skinWith(1L, skin, null));
        injectedInstance.invalidate(MC_UUID);
        byte[] rendered = providerInstance.avatar(MC_UUID.toString(), 64, false);

        assertArrayEquals(AvatarRenderer.render(AvatarRenderer.buildSheet(skin), 64, false), rendered,
                "另一实例上的 invalidate 也必须让负缓存立即失效");
    }

    private static Cache<String, byte[]> newCache() {
        return Caffeine.newBuilder().maximumSize(64).build();
    }

    private static SkinPO skinWith(Long id, byte[] skinImg, byte[] avatar) {
        SkinPO po = new SkinPO();
        po.setId(id);
        po.setMcUuid(MC_UUID);
        po.setSkinImg(skinImg);
        po.setAvatar(avatar);
        return po;
    }

    private static ISkinService fakeSkinService(Function<Object[], Object> getOne) {
        return (ISkinService) Proxy.newProxyInstance(
                ISkinService.class.getClassLoader(),
                new Class<?>[]{ISkinService.class},
                (proxy, method, args) -> {
                    if ("getOne".equals(method.getName())) return getOne.apply(args);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static AvatarDefaultProvider unreachableProvider() {
        return new AvatarDefaultProvider(null) {
            @Override
            public byte[] load(int size) {
                throw new AssertionError("不应回落到默认头像");
            }
        };
    }

    private static byte[] syntheticSkin() throws Exception {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        for (int y = 8; y < 16; y++) {
            for (int x = 8; x < 16; x++) image.setRGB(x, y, FACE_FILL);
        }
        for (int y = 8; y < 16; y++) {
            for (int x = 40; x < 48; x++) image.setRGB(x, y, HAT_FILL);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "PNG", out);
        return out.toByteArray();
    }
}
