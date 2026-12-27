package xyz.apleax.ALogin.Service.Account;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import xyz.apleax.ALogin.POJO.PepperFile;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T3：PepperService 的加载/校验/语义/轮换/保留/丢失保护
 * <p>
 * 覆盖规格 §8.2 pepper 场景 1、6、7、8、9、10、11（1 由注册流程覆盖，此处覆盖文件侧语义）。
 * 测试全部使用 {@link TempDir}，不污染仓库；账号计数通过 {@link PepperService.AccountCounter} 探针注入。
 *
 * @author Apleax
 */
class PepperServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long DAY_MS = Duration.ofDays(1).toMillis();
    private static final String SECRET_A = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
    private static final String SECRET_B = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100";

    @TempDir
    Path tempDir;

    private Path file;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("peppers.json");
    }

    // ===== 读取语义 =====

    @Test
    void exposesCurrentSecretAndKnownVersions() throws IOException {
        writeFile(2, Map.of(1, version(SECRET_A, now()), 2, version(SECRET_B, now())));
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        service.start();

        assertEquals(2, service.current());
        assertTrue(service.isKnown(1));
        assertTrue(service.isKnown(2));
        assertFalse(service.isKnown(3));
        assertNull(service.secret(3), "未知版本必须返回 null（调用方据此抛 401014）");
        assertEquals(32, service.secret(2).length, "secret 解出来必须是 32 字节");
        assertArrayEquals(hexToBytes(SECRET_B), service.secret(2));
        assertArrayEquals(hexToBytes(SECRET_B), service.currentSecret());
    }

    // ===== 新库无文件：自动建 v1（§8.2#8） =====

    @Test
    void createsVersionOneWhenFileMissingAndNoPepperAccounts() throws IOException {
        CountingCounter counter = new CountingCounter(0);
        PepperService service = new PepperService(true, file, counter);
        service.start();

        assertEquals(1, service.current());
        assertTrue(service.isKnown(1));
        assertNotNull(service.secret(1));
        assertEquals(32, service.secret(1).length);
        assertEquals(1, counter.allCalls, "建 v1 前必须查一次库（pepper_version IS NOT NULL）");

        PepperFile persisted = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), PepperFile.class);
        assertEquals(1, persisted.current());
        assertEquals(64, persisted.versions().get(1).secret().length(), "secret 必须是 64 位 hex（32 字节）");
        assertTrue(Files.exists(tempDir.resolve("peppers.json.lock")), "轮换/写入必须使用同目录文件锁");
    }

    // ===== 坏文件 fail-fast（§8.2#11） =====

    @Test
    void rejectsFileWithoutCurrentVersion() throws IOException {
        writeRaw("{\"current\":2,\"versions\":{\"1\":{\"secret\":\"" + SECRET_A + "\",\"createdAt\":1}}}");
        assertStartupRejected();
    }

    @Test
    void rejectsFileWithNonHexSecret() throws IOException {
        writeRaw("{\"current\":1,\"versions\":{\"1\":{\"secret\":\"zz11\",\"createdAt\":1}}}");
        assertStartupRejected();
    }

    @Test
    void rejectsFileWithTooShortSecret() throws IOException {
        // 32 位 hex = 16 字节 < 32 字节
        writeRaw("{\"current\":1,\"versions\":{\"1\":{\"secret\":\"" + "ab".repeat(16) + "\",\"createdAt\":1}}}");
        assertStartupRejected();
    }

    @Test
    void rejectsFileWithInvalidCreatedAt() throws IOException {
        writeRaw("{\"current\":1,\"versions\":{\"1\":{\"secret\":\"" + SECRET_A + "\",\"createdAt\":0}}}");
        assertStartupRejected();
    }

    @Test
    void rejectsFileWithoutVersions() throws IOException {
        writeRaw("{\"current\":1,\"versions\":{}}");
        assertStartupRejected();
    }

    @Test
    void rejectsMalformedJson() throws IOException {
        writeRaw("{ not json ");
        assertStartupRejected();
    }

    // ===== 文件丢失保护（§8.2#7） =====

    @Test
    void refusesStartupWhenFileMissingButAccountsHavePepperVersion() {
        CountingCounter counter = new CountingCounter(7);
        PepperService service = new PepperService(true, file, counter);

        IllegalStateException error = assertThrows(IllegalStateException.class, service::start);
        assertTrue(error.getMessage().contains("peppers.json"), "错误信息必须给出文件路径：" + error.getMessage());
        assertTrue(error.getMessage().contains("7"), "错误信息必须给出受影响账号数：" + error.getMessage());
        assertFalse(Files.exists(file), "拒绝启动时不得创建新文件");
    }

    @Test
    void disabledServiceAlsoRefusesStartupWhenFileMissingButAccountsHavePepperVersion() {
        // 回滚场景下开关为 false，但库中已有 pepper 账号：文件不能悄悄重建，必须拒绝启动
        PepperService service = new PepperService(false, file, new CountingCounter(3));
        assertThrows(IllegalStateException.class, service::start);
        assertFalse(Files.exists(file));
    }

    @Test
    void disabledServiceCreatesVersionOneForFreshDatabase() throws IOException {
        PepperService service = new PepperService(false, file, new CountingCounter(0));
        service.start();
        assertTrue(Files.exists(file));
        assertEquals(1, service.current());
    }

    // ===== enabled=false 语义（§3.5 回滚安全） =====

    @Test
    void disabledServiceStillVerifiesExistingPepperVersions() throws IOException {
        long old = now() - Duration.ofDays(31).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, old), 2, version(SECRET_B, old)));
        String before = Files.readString(file, StandardCharsets.UTF_8);
        PepperService service = new PepperService(false, file, new CountingCounter(0));
        service.start();

        // 关闭时不轮换：current 保持 2，文件不被改写
        assertEquals(2, service.current());
        assertEquals(before, Files.readString(file, StandardCharsets.UTF_8), "enabled=false 不得改写 peppers.json");
        assertTrue(service.isKnown(2));
        assertArrayEquals(hexToBytes(SECRET_A), service.secret(1));
    }

    // ===== 轮换（§8.2#9） =====

    @Test
    void rotatesWhenCurrentVersionIsOlderThanThirtyDays() throws IOException {
        long old = now() - Duration.ofDays(31).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, old), 2, version(SECRET_B, old)));
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        service.start();

        assertEquals(3, service.current(), "current 满 30 天必须轮换出新版本 3");
        assertTrue(service.isKnown(1), "旧版本在 180 天保留期内必须仍然可验证");
        assertTrue(service.isKnown(2));
        assertArrayEquals(hexToBytes(SECRET_A), service.secret(1));

        PepperFile persisted = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), PepperFile.class);
        assertEquals(3, persisted.current());
        assertTrue(persisted.versions().containsKey(1));
        assertTrue(persisted.versions().containsKey(2));
        assertNotEquals(SECRET_A, persisted.versions().get(3).secret());
        assertEquals(64, persisted.versions().get(3).secret().length());
    }

    @Test
    void doesNotRotateWhenCurrentVersionIsFresh() throws IOException {
        writeFile(2, Map.of(1, version(SECRET_A, now()), 2, version(SECRET_B, now())));
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        service.start();

        assertEquals(2, service.current());
        assertFalse(service.isKnown(3));
    }

    // ===== 保留清理（§8.2#10） =====

    @Test
    void removesExpiredVersionAndQueriesAccountCount() throws IOException {
        long expired = now() - Duration.ofDays(181).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, expired), 2, version(SECRET_B, now())));
        CountingCounter counter = new CountingCounter(0);
        counter.withVersionCount(1, 7);
        PepperService service = new PepperService(true, file, counter);
        service.start();

        assertEquals(2, service.current());
        assertFalse(service.isKnown(1), "超过 180 天的非 current 版本必须被移除");
        assertTrue(service.isKnown(2));
        assertNull(service.secret(1));
        assertEquals(1, counter.versionCalls.getOrDefault(1, 0), "移除前必须查一次使用该版本的账号数");

        PepperFile persisted = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), PepperFile.class);
        assertFalse(persisted.versions().containsKey(1), "过期版本必须从文件中移除");
    }

    @Test
    void rotatesAndThenRemovesOldCurrentWhenItIsAlsoExpired() throws IOException {
        // current 已 200 天未更新：先轮换出新版本，旧 current 变成非 current 且超过 180 天，被保留期清理移除
        long old = now() - Duration.ofDays(200).toMillis();
        writeFile(1, Map.of(1, version(SECRET_A, old)));
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        service.start();

        assertEquals(2, service.current());
        assertFalse(service.isKnown(1), "超过 180 天的旧 current 在轮换后必须被移除（对应 401014）");
        assertTrue(service.isKnown(2));
    }

    // ===== 启动时轮换/清理（规格 §3.5「自动轮换：启动时 + 每次读取」） =====

    @Test
    void startRotatesExpiredCurrentWithoutAnyReadCall() throws IOException {
        long old = now() - Duration.ofDays(31).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, old), 2, version(SECRET_B, old)));
        PepperService service = new PepperService(true, file, new CountingCounter(0));

        service.start();

        // 直接读文件断言语义：不调用 service.current()/isKnown()，避免"懒轮换"掩盖启动未轮换
        PepperFile persisted = readPersisted();
        assertEquals(3, persisted.current(), "start() 必须完成 30 天轮换，不能等首次读取");
        assertTrue(persisted.versions().containsKey(1), "旧版本仍在 180 天保留期内");
        assertTrue(persisted.versions().containsKey(2));
        assertEquals(SECRET_A, persisted.versions().get(1).secret(), "旧版本 secret 不得改变");
        assertNotEquals(SECRET_B, persisted.versions().get(3).secret());
        assertEquals(64, persisted.versions().get(3).secret().length());
    }

    @Test
    void startRemovesRetentionExpiredVersionWithoutAnyReadCall() throws IOException {
        long expired = now() - Duration.ofDays(181).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, expired), 2, version(SECRET_B, now())));
        CountingCounter counter = new CountingCounter(0);
        counter.withVersionCount(1, 5);

        new PepperService(true, file, counter).start();

        assertEquals(1, counter.versionCalls.getOrDefault(1, 0), "启动时保留清理必须查一次受影响账号数");
        PepperFile persisted = readPersisted();
        assertFalse(persisted.versions().containsKey(1), "超过 180 天的非 current 版本必须在启动时移除");
        assertEquals(2, persisted.current());
    }

    @Test
    void startKeepsOldCurrentWhenRotationWriteFails() throws IOException {
        Assumptions.assumeTrue(filesystemHasDosReadonly(),
                "非 Windows 文件系统无法用 DOS 只读属性稳定制造写失败，本用例跳过（已在报告中注明）");
        long old = now() - Duration.ofDays(31).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, old), 2, version(SECRET_B, old)));
        String before = Files.readString(file, StandardCharsets.UTF_8);
        Files.setAttribute(file, "dos:readonly", true);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        Logger pepperLogger = (Logger) LoggerFactory.getLogger(PepperService.class);
        appender.start();
        pepperLogger.addAppender(appender);
        try {
            PepperService service = new PepperService(true, file, new CountingCounter(0));
            assertDoesNotThrow(service::start, "轮换写失败不得让启动失败");
            // 只有 start() 内真的尝试过轮换并失败，才会在这里就出现 ERROR（懒轮换此时还没被触发）
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                            && event.getFormattedMessage().contains("轮换/清理失败")),
                    "启动时轮换写失败必须记 ERROR");
            assertEquals(2, service.current(), "写失败必须继续用旧 current（60s 节流内不会重试）");
            assertEquals(before, Files.readString(file, StandardCharsets.UTF_8), "写失败不得改写原文件");
        } finally {
            pepperLogger.detachAppender(appender);
            Files.setAttribute(file, "dos:readonly", false);
        }
    }

    // ===== 红队 A#3：文件锁内轮换 + 外部变更刷新内存 =====

    @Test
    void refreshesInMemoryStateFromExternalFileChange() throws Exception {
        writeFile(1, Map.of(1, version(SECRET_A, now())));
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        service.start(); // 启动检查：current 新鲜，不轮换
        assertEquals(1, service.current());

        // 外部（另一个实例 / 人工恢复）直接把文件改成 current=2 —— 不经本实例写
        writeFile(2, Map.of(1, version(SECRET_A, now()), 2, version(SECRET_B, now())));
        resetRotationCheckClock(service);

        assertEquals(2, service.current(), "锁内读到合法 latest 后必须刷新内存 data，不能继续用旧 current");
        assertTrue(service.isKnown(2));
        assertArrayEquals(hexToBytes(SECRET_B), service.secret(2));
    }

    @Test
    void concurrentRotationChecksRotateOnlyOnce() throws Exception {
        long old = now() - Duration.ofDays(31).toMillis();
        writeFile(1, Map.of(1, version(SECRET_A, old)));
        PepperService service = new PepperService(true, file, new CountingCounter(0));

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return service.current();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Integer> result : results) {
                assertEquals(2, result.get(10, TimeUnit.SECONDS),
                        "并发检查只能轮换一次，所有线程都必须看到新 current=2");
            }
        } finally {
            pool.shutdownNow();
        }

        PepperFile persisted = readPersisted();
        assertEquals(2, persisted.current());
        assertEquals(Set.of(1, 2), persisted.versions().keySet(), "只能新增一个版本（不得重复轮换/重复版本号）");
    }

    @Test
    void concurrentReaderWaitsForInFlightRotationInsteadOfReturningOldCurrent() throws Exception {
        // 当前版本满 30 天触发轮换，同时存在超过 180 天的旧版本触发保留清理。
        // 在锁内的保留清理账号计数处用闩锁卡住轮换，确定性地制造"检查已开始、data 尚未刷新"的窗口：
        // 旧实现此时已推进 lastCheckAt，并发读者会走 fast path 直接读到轮换前的 current=2；
        // 修复后读者必须进锁等待，轮换完成后拿到 current=3。
        long old = now() - Duration.ofDays(31).toMillis();
        long expired = now() - Duration.ofDays(181).toMillis();
        writeFile(2, Map.of(1, version(SECRET_A, expired), 2, version(SECRET_B, old)));
        CountDownLatch rotationInProgress = new CountDownLatch(1);
        CountDownLatch allowRotationToFinish = new CountDownLatch(1);
        PepperService.AccountCounter blockingCounter = new PepperService.AccountCounter() {
            @Override
            public long countAll() {
                return 0;
            }

            @Override
            public long countByVersion(int version) {
                rotationInProgress.countDown();
                try {
                    allowRotationToFinish.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            }
        };
        PepperService service = new PepperService(true, file, blockingCounter);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> rotation = pool.submit(service::start);
            assertTrue(rotationInProgress.await(5, TimeUnit.SECONDS),
                    "轮换检查必须已进入锁内的保留清理账号计数（轮换尚未落盘）");
            Future<Integer> reader = pool.submit(service::current);
            allowRotationToFinish.countDown();
            assertEquals(3, reader.get(10, TimeUnit.SECONDS),
                    "轮换进行中到达的读者必须等待轮换完成并看到新 current=3，不能返回旧 current=2");
            rotation.get(10, TimeUnit.SECONDS);
        } finally {
            allowRotationToFinish.countDown();
            pool.shutdownNow();
        }
        assertEquals(3, service.current());
        PepperFile persisted = readPersisted();
        assertEquals(3, persisted.current());
        assertEquals(Set.of(2, 3), persisted.versions().keySet(), "轮换新增 3，超 180 天的旧版本 1 被清理");
    }

    /**
     * 把 60 秒轮换检查节流清零（模拟"距上次检查已超过 60s"），避免测试等待
     */
    private static void resetRotationCheckClock(PepperService service) throws Exception {
        Field field = PepperService.class.getDeclaredField("lastCheckAt");
        field.setAccessible(true);
        field.setLong(service, 0L);
    }

    // ===== 工具 =====

    private static boolean filesystemHasDosReadonly() {
        // DOS readonly 只阻止 Windows 覆盖/删除；类 Unix 的原子替换只受目录写权限约束，
        // 即使文件带 readonly 位也能成功轮换，无法用该属性注入写失败。仅在 Windows 执行。
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                && FileSystems.getDefault().supportedFileAttributeViews().contains("dos");
    }

    private PepperFile readPersisted() throws IOException {
        return MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), PepperFile.class);
    }

    private long now() {
        return System.currentTimeMillis();
    }

    private static PepperFile.PepperVersion version(String secret, long createdAt) {
        return new PepperFile.PepperVersion(secret, createdAt);
    }

    private void writeFile(int current, Map<Integer, PepperFile.PepperVersion> versions) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsString(new PepperFile(current, versions)), StandardCharsets.UTF_8);
    }

    private void writeRaw(String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    private void assertStartupRejected() {
        PepperService service = new PepperService(true, file, new CountingCounter(0));
        assertThrows(IllegalStateException.class, service::start, "坏文件必须 fail-fast 拒绝启动");
    }

    private static byte[] hexToBytes(String hex) {
        return java.util.HexFormat.of().parseHex(hex);
    }

    /**
     * 可注入的计数探针：模拟 {@code SELECT COUNT(*)}，并记录调用次数
     */
    private static final class CountingCounter implements PepperService.AccountCounter {
        private final long allValue;
        private final Map<Integer, Long> versionValues = new HashMap<>();
        private final Map<Integer, Integer> versionCalls = new HashMap<>();
        private int allCalls;

        private CountingCounter(long allValue) {
            this.allValue = allValue;
        }

        void withVersionCount(int version, long count) {
            versionValues.put(version, count);
        }

        @Override
        public long countAll() {
            allCalls++;
            return allValue;
        }

        @Override
        public long countByVersion(int version) {
            versionCalls.merge(version, 1, Integer::sum);
            return versionValues.getOrDefault(version, 0L);
        }
    }
}
