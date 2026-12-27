package xyz.apleax.ALogin.Service.Bedrock;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.UserConfigPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.Handoff;
import xyz.apleax.ALogin.Service.Account.AccountLoginStateService;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.User.UserConfigServiceImpl;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基岩 XUID 免密 autoLogin 成功登录也必须写 last_login_time（不写 IP）。
 */
class BedrockServiceImplAutoLoginTest {
    private static final String ACCOUNT = "10000001";
    private static final String XUID = "2535412345678901";

    private final List<String> recordedAccounts = new ArrayList<>();
    private final List<Long> recordedTimes = new ArrayList<>();
    private BedrockServiceImpl service;

    @BeforeEach
    void setUp() {
        SaTokenContextMockUtil.setMockContext();
        LoadingCache<String, AccountPO> accountCache = Caffeine.newBuilder().build(account -> {
            AccountPO po = new AccountPO();
            po.setAccount(account);
            po.setBedrockXuid(XUID);
            po.setBedrockName("BedrockTester");
            return po;
        });
        LoadingCache<AccountIndexCache, String> accountIndexCache = Caffeine.newBuilder().build(index ->
                index.index() == AccountType.BEDROCK_XUID && XUID.equals(index.value()) ? ACCOUNT : null);
        LoadingCache<String, UserConfigPO> userConfigCache = Caffeine.newBuilder().build(UserConfigPO::defaults);
        UserConfigServiceImpl userConfigService = new UserConfigServiceImpl(null, userConfigCache, null);
        Cache<String, Handoff> handoffCache = Caffeine.newBuilder().build();
        PremiumAssertionService assertion = new PremiumAssertionService() {
            @Override
            public boolean matchesSharedKey(String key) {
                return "test-key".equals(key);
            }
        };
        AccountLoginStateService loginStateService = new AccountLoginStateService(null) {
            @Override
            public boolean recordLoginWithoutIp(String account, long loginTime) {
                recordedAccounts.add(account);
                recordedTimes.add(loginTime);
                return true;
            }
        };
        service = new BedrockServiceImpl(assertion, null, accountCache, accountIndexCache, userConfigService, handoffCache,
                loginStateService);
    }

    @AfterEach
    void tearDown() {
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void successfulAutoLoginRecordsLastLoginTimeWithoutIp() {
        long before = System.currentTimeMillis();
        String token = service.autoLogin("test-key", XUID, null);

        assertNotNull(token);
        assertFalse(token.isBlank());
        assertEquals(List.of(ACCOUNT), recordedAccounts, "免密自动登录成功必须记录登录时间");
        assertEquals(1, recordedTimes.size());
        assertTrue(recordedTimes.getFirst() >= before && recordedTimes.getFirst() <= System.currentTimeMillis());
    }

    @Test
    void failedKeyDoesNotRecordLoginTime() {
        try {
            service.autoLogin("wrong-key", XUID, null);
        } catch (RuntimeException expected) {
            // 预期鉴权失败
        }
        assertTrue(recordedAccounts.isEmpty(), "密钥错误导致登录失败时不得记录登录时间");
        assertTrue(recordedTimes.isEmpty());
    }
}
