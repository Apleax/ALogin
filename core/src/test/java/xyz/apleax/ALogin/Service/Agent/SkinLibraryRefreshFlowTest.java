package xyz.apleax.ALogin.Service.Agent;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.Service.User.AvatarServiceImpl;
import xyz.apleax.ALogin.Service.User.SkinLibraryServiceImpl;
import xyz.apleax.ALogin.Service.User.SkinPersistenceService;
import xyz.apleax.ALogin.Service.User.SkinPropertiesService;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 衣柜切换与刷新调度的接缝：已激活快速返回、真实切换后调度、写库失败不调度。
 */
class SkinLibraryRefreshFlowTest {
    private static final String ACCOUNT = "69165416";
    private static final long ITEM_ID = 9001L;
    private static final UUID MC_UUID = UUID.fromString("7026783d-c75e-3b2f-aa1b-30a8ba84c250");
    private static final UUID OLD_SKIN = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID NEW_SKIN = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final GameProfile.Property NEW_TEXTURE =
            new GameProfile.Property("textures", "new-value", "new-signature");

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, SkinLibraryPO.class);
        TableInfoHelper.initTableInfo(assistant, SkinPO.class);
    }

    @BeforeEach
    void login() {
        SaTokenContextMockUtil.setMockContext();
        StpUtil.login(ACCOUNT);
    }

    @AfterEach
    void logout() {
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void alreadyActiveReturnsWithoutWritingInvalidatingOrScheduling() {
        Harness h = new Harness(NEW_SKIN, false);

        assertTrue(h.service.useSkinLibraryItem(ITEM_ID));

        assertEquals(List.of("id,skin_uuid"), h.librarySelects, "快速路径只查标识字段，不拉原图/头像 BLOB");
        assertEquals(1, h.libraryQueries.get(), "已激活时不得再查完整条目");
        assertEquals(0, h.writes.size(), "已激活时不写库");
        assertEquals(0, h.propertyInvalidations.size(), "已激活时不失效皮肤属性缓存");
        assertEquals(0, h.avatarInvalidations.size(), "已激活时不失效头像缓存");
        assertTrue(h.timer.tasks.isEmpty(), "已激活时不安排刷新");
        assertTrue(h.calls.isEmpty());
    }

    @Test
    void alreadyActiveDoesNotCancelOrRearmExistingPendingRefresh() {
        Harness h = new Harness(OLD_SKIN, false);
        // 先把当前皮肤切成 NEW，产生一个待触发的刷新
        h.clock.set(1_000);
        assertTrue(h.service.useSkinLibraryItem(ITEM_ID));
        assertEquals(1, h.writes.size());
        ManualTimer.Task first = h.timer.last();

        // 再次选择同一当前皮肤：应走快速路径，不写库，也不重排既有防抖任务
        h.clock.set(1_100);
        assertTrue(h.service.useSkinLibraryItem(ITEM_ID));
        assertEquals(1, h.writes.size());
        assertEquals(1, h.timer.tasks.size());
        assertSame(first, h.timer.last());
        assertFalse(first.cancelled, "幂等请求不得取消或重排原本待发的刷新");
    }

    @Test
    void realSwitchWritesInvalidatesThenSchedulesLatestBroadcastAfterDebounce() {
        Harness h = new Harness(OLD_SKIN, false);
        h.clock.set(1_000);

        assertTrue(h.service.useSkinLibraryItem(ITEM_ID));

        assertEquals(1, h.writes.size());
        Write write = h.writes.getFirst();
        assertEquals(MC_UUID, write.mcUuid);
        assertEquals(NEW_SKIN, write.skinUuid);
        assertEquals(List.of(NEW_TEXTURE), write.properties);
        assertEquals(List.of(MC_UUID), h.propertyInvalidations);
        assertEquals(List.of(MC_UUID), h.avatarInvalidations);
        assertEquals(1, h.timer.tasks.size());
        assertEquals(300L, h.timer.last().delayMillis);
        assertEquals(List.of("id,skin_uuid"), h.librarySelects.subList(0, 1));
        assertTrue(h.calls.isEmpty(), "防抖到期前不得广播");

        h.clock.set(1_300);
        h.timer.last().run();

        assertEquals(1, h.calls.size());
        assertEquals(MC_UUID, h.calls.getFirst().playerUuid);
        assertEquals("new-value", h.calls.getFirst().value);
        assertEquals("new-signature", h.calls.getFirst().signature);
    }

    @Test
    void writeFailureDoesNotInvalidateOrSchedule() {
        Harness h = new Harness(OLD_SKIN, true);

        assertThrows(IllegalStateException.class, () -> h.service.useSkinLibraryItem(ITEM_ID));

        assertTrue(h.propertyInvalidations.isEmpty());
        assertTrue(h.avatarInvalidations.isEmpty());
        assertTrue(h.timer.tasks.isEmpty());
        assertTrue(h.calls.isEmpty());
    }

    private static final class Harness {
        final MutableClock clock = new MutableClock(1_000);
        final ManualTimer timer = new ManualTimer();
        final List<String> librarySelects = new ArrayList<>();
        final AtomicInteger libraryQueries = new AtomicInteger();
        final List<Write> writes = new ArrayList<>();
        final List<UUID> propertyInvalidations = new ArrayList<>();
        final List<UUID> avatarInvalidations = new ArrayList<>();
        final List<Call> calls = new ArrayList<>();
        final SkinLibraryServiceImpl service;
        private final AtomicReference<UUID> activeSkin = new AtomicReference<>();
        private final AtomicReference<List<GameProfile.Property>> currentProperties =
                new AtomicReference<>(List.of());

        Harness(UUID initialActiveSkin, boolean failWrite) {
            SkinLibraryPO header = new SkinLibraryPO();
            header.setId(ITEM_ID);
            header.setAccount(ACCOUNT);
            header.setSkinUuid(NEW_SKIN);

            SkinLibraryPO full = new SkinLibraryPO();
            full.setId(ITEM_ID);
            full.setAccount(ACCOUNT);
            full.setSkinUuid(NEW_SKIN);
            full.setSkinImg(new byte[]{1, 2, 3});
            full.setAvatar(new byte[]{4, 5});
            full.setProperties(List.of(NEW_TEXTURE));

            ISkinLibraryService library = proxy(ISkinLibraryService.class, (method, args) -> switch (method) {
                case "getOne" -> {
                    String select = ((LambdaQueryWrapper<?>) args[0]).getSqlSelect();
                    if (select != null) librarySelects.add(select);
                    yield libraryQueries.incrementAndGet() % 2 == 1 ? header : full;
                }
                default -> throw new UnsupportedOperationException(method);
            });

            AccountPO account = new AccountPO();
            account.setAccount(ACCOUNT);
            account.setMcUuid(MC_UUID);
            LoadingCache<String, AccountPO> accountCache = Caffeine.newBuilder().build(key -> account);
            Cache<String, byte[]> renderCache = Caffeine.newBuilder().build();

            ISkinService skinService = proxy(ISkinService.class, (method, args) -> switch (method) {
                case "getOne" -> {
                    SkinPO row = new SkinPO();
                    row.setMcUuid(MC_UUID);
                    row.setSkinUuid(activeSkin.get());
                    yield row;
                }
                default -> throw new UnsupportedOperationException(method);
            });

            SkinPersistenceService persistence = new SkinPersistenceService(null, null) {
                @Override
                public void writeSkin(UUID mcUuid, UUID skinUuid, byte[] skinData,
                                      byte[] avatarSheet, List<GameProfile.Property> properties) {
                    if (failWrite) throw new IllegalStateException("db write failed");
                    writes.add(new Write(mcUuid, skinUuid, properties));
                    activeSkin.set(skinUuid);
                    currentProperties.set(properties);
                }
            };

            AvatarServiceImpl avatarService = new AvatarServiceImpl(null, null, null, null) {
                @Override
                public void invalidate(UUID mcUuid) {
                    avatarInvalidations.add(mcUuid);
                }
            };

            SkinPropertiesService propertiesService = new SkinPropertiesService(null) {
                @Override
                public List<GameProfile.Property> get(UUID mcUuid) {
                    return currentProperties.get();
                }

                @Override
                public void invalidate(UUID mcUuid) {
                    propertyInvalidations.add(mcUuid);
                }
            };

            activeSkin.set(initialActiveSkin);
            SkinRefreshScheduler scheduler = new SkinRefreshScheduler(propertiesService,
                    (playerUuid, value, signature) -> calls.add(new Call(playerUuid, value, signature)),
                    true, 300L, 1_000L, clock, timer);

            this.service = new SkinLibraryServiceImpl(library, skinService, persistence, avatarService,
                    null, propertiesService, scheduler, accountCache, renderCache);
        }

        @SuppressWarnings("unchecked")
        private static <T> T proxy(Class<T> type, MethodHandler handler) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "toString" -> "Fake" + type.getSimpleName();
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> handler.handle(method.getName(), args);
                    });
        }
    }

    @FunctionalInterface
    private interface MethodHandler {
        Object handle(String method, Object[] args);
    }

    private record Write(UUID mcUuid, UUID skinUuid, List<GameProfile.Property> properties) {
    }

    private record Call(UUID playerUuid, String value, String signature) {
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong();

        MutableClock(long millis) {
            this.millis.set(millis);
        }

        void set(long value) {
            millis.set(value);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    private static final class ManualTimer implements SkinRefreshScheduler.Timer {
        final List<Task> tasks = new ArrayList<>();

        @Override
        public SkinRefreshScheduler.Cancellable schedule(Runnable task, long delayMillis) {
            Task scheduled = new Task(task, delayMillis);
            tasks.add(scheduled);
            return () -> scheduled.cancelled = true;
        }

        Task last() {
            return tasks.getLast();
        }

        private static final class Task implements Runnable {
            private final Runnable delegate;
            private final long delayMillis;
            private boolean cancelled;

            private Task(Runnable delegate, long delayMillis) {
                this.delegate = delegate;
                this.delayMillis = delayMillis;
            }

            @Override
            public void run() {
                delegate.run();
            }
        }
    }
}
