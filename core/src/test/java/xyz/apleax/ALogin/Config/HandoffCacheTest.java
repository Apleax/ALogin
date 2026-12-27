package xyz.apleax.ALogin.Config;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.POJO.Handoff;
import xyz.apleax.ALogin.Service.Bedrock.BedrockServiceImpl;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基岩版登录交接票据：签发覆盖、一次性消费、过期，以及密钥 / XUID / serverId / 令牌四类错误码。
 * <p>
 * 缓存直接复用 {@link CaffeineConfig#handoffCache(Duration, long)}（与生产同一条构造路径），
 * 只有 TTL 用短值以便毫秒级验证过期；sa-token 用官方 mock context，不依赖数据库与 Solon 容器。
 */
class HandoffCacheTest {
    private static final String SECRET = "handoff-test-secret";
    private static final String XUID = "2535400000000001";
    private static final String SERVER = "main";
    private static final String OTHER_SERVER = "lobby";

    private boolean originalEnabled;
    private String originalSecret;

    @BeforeEach
    void setUp() throws Exception {
        SaTokenContextMockUtil.setMockContext();
        // PremiumAssertionService 的配置是 Solon 注入的静态字段，单测里用反射打开共享密钥校验
        originalEnabled = (boolean) staticField("enabled").get(null);
        originalSecret = (String) staticField("secret").get(null);
        staticField("enabled").set(null, true);
        staticField("secret").set(null, SECRET);
    }

    @AfterEach
    void tearDown() throws Exception {
        staticField("enabled").set(null, originalEnabled);
        staticField("secret").set(null, originalSecret);
        SaTokenContextMockUtil.clearContext();
    }

    private static Field staticField(String name) throws NoSuchFieldException {
        Field field = PremiumAssertionService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Cache<String, Handoff> cache() {
        return CaffeineConfig.handoffCache(Duration.ofSeconds(60), 3_000);
    }

    private static BedrockServiceImpl service(Cache<String, Handoff> cache) {
        return new BedrockServiceImpl(new PremiumAssertionService(), null, null, null, null, cache, null);
    }

    private static String login(String account) {
        StpUtil.login(account);
        return StpUtil.getTokenValue();
    }

    private static ErrorCode errorOf(Executable executable) {
        return assertThrows(ApiException.class, executable).errorCode();
    }

    @Test
    void issuedTicketCanBeConsumedOnceAndRecordsAccount() {
        Cache<String, Handoff> cache = cache();
        BedrockServiceImpl service = service(cache);
        String token = login("handoff-alice");

        assertTrue(service.handoff(SECRET, XUID, token, SERVER));

        Handoff stored = cache.asMap().get(SERVER + ":" + XUID);
        assertNotNull(stored, "票据键必须是 serverId:xuid");
        assertEquals(token, stored.token());
        assertEquals("handoff-alice", stored.account());
        assertTrue(stored.issuedAt() > 0);

        assertEquals(token, service.consumeHandoff(SECRET, XUID, SERVER));
        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, SERVER)));
    }

    @Test
    void reissueOverwritesWithLatestToken() {
        BedrockServiceImpl service = service(cache());
        String first = login("handoff-bob-1");
        String latest = login("handoff-bob-2");

        service.handoff(SECRET, XUID, first, SERVER);
        service.handoff(SECRET, XUID, latest, SERVER);

        assertEquals(latest, service.consumeHandoff(SECRET, XUID, SERVER), "同一 key 重复签发应保留最新登录");
        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, SERVER)));
    }

    @Test
    void expiredTicketIsNotFound() throws InterruptedException {
        Cache<String, Handoff> cache = CaffeineConfig.handoffCache(Duration.ofMillis(40), 100);
        BedrockServiceImpl service = service(cache);
        service.handoff(SECRET, XUID, login("handoff-expired"), SERVER);

        Thread.sleep(250);
        cache.cleanUp();
        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, SERVER)));
    }

    @Test
    void wrongSharedKeyIsRejected() {
        BedrockServiceImpl service = service(cache());
        String token = login("handoff-wrong-key");

        assertEquals(ErrorCode.CLIENT_KEY_MISMATCH,
                errorOf(() -> service.handoff("wrong-secret", XUID, token, SERVER)));
        assertEquals(ErrorCode.CLIENT_KEY_MISMATCH,
                errorOf(() -> service.consumeHandoff("wrong-secret", XUID, SERVER)));
        // 错密钥没有签发票据：换正确密钥也消费不到
        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, SERVER)));
    }

    @Test
    void ticketIsBoundToServerId() {
        BedrockServiceImpl service = service(cache());
        String token = login("handoff-server-bound");
        service.handoff(SECRET, XUID, token, SERVER);

        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, OTHER_SERVER)));
        assertEquals(token, service.consumeHandoff(SECRET, XUID, SERVER), "错 serverId 不应消费掉原票据");
    }

    @Test
    void malformedServerIdIsRejected() {
        BedrockServiceImpl service = service(cache());
        String token = login("handoff-bad-server");
        String badServerId = "bad server!";

        assertEquals(ErrorCode.BEDROCK_HANDOFF_SERVER_INVALID,
                errorOf(() -> service.handoff(SECRET, XUID, token, badServerId)));
        assertEquals(ErrorCode.BEDROCK_HANDOFF_SERVER_INVALID,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, badServerId)));
    }

    @Test
    void unknownOrBlankTokenIsRejected() {
        BedrockServiceImpl service = service(cache());

        assertEquals(ErrorCode.BEDROCK_HANDOFF_TOKEN_INVALID,
                errorOf(() -> service.handoff(SECRET, XUID, "no-such-token", SERVER)));
        assertEquals(ErrorCode.BEDROCK_HANDOFF_TOKEN_INVALID,
                errorOf(() -> service.handoff(SECRET, XUID, "  ", SERVER)));
        assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND,
                errorOf(() -> service.consumeHandoff(SECRET, XUID, SERVER)));
    }

    @Test
    void invalidXuidIsRejected() {
        BedrockServiceImpl service = service(cache());
        String token = login("handoff-bad-xuid");

        assertEquals(ErrorCode.BEDROCK_XUID_INVALID,
                errorOf(() -> service.handoff(SECRET, "12a", token, SERVER)));
        assertEquals(ErrorCode.BEDROCK_XUID_INVALID,
                errorOf(() -> service.handoff(SECRET, "1".repeat(33), token, SERVER)));
        assertEquals(ErrorCode.BEDROCK_XUID_INVALID,
                errorOf(() -> service.consumeHandoff(SECRET, "12a", SERVER)));
    }

    @Test
    void concurrentConsumeSucceedsExactlyOnce() throws Exception {
        BedrockServiceImpl service = service(cache());
        String token = login("handoff-concurrent");
        service.handoff(SECRET, XUID, token, SERVER);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<String>> tasks = List.of(
                    () -> {
                        start.await();
                        return service.consumeHandoff(SECRET, XUID, SERVER);
                    },
                    () -> {
                        start.await();
                        return service.consumeHandoff(SECRET, XUID, SERVER);
                    });
            List<Future<String>> futures = tasks.stream().map(pool::submit).toList();
            start.countDown();

            int successes = 0;
            int notFound = 0;
            for (Future<String> future : futures) {
                try {
                    assertEquals(token, future.get(5, TimeUnit.SECONDS));
                    successes++;
                } catch (ExecutionException e) {
                    ApiException api = assertInstanceOf(ApiException.class, e.getCause());
                    assertEquals(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND, api.errorCode());
                    notFound++;
                }
            }
            assertEquals(1, successes, "票据只能被消费一次");
            assertEquals(1, notFound, "另一个消费者必须拿到 404012");
        } finally {
            pool.shutdownNow();
        }
    }
}
