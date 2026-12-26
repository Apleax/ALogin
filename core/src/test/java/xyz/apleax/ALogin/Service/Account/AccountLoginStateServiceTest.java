package xyz.apleax.ALogin.Service.Account;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * account_login_state 读写语义：新账号懒建行、登录写 IP+时间、仅登录时间不覆盖 IP、仅 IP 不覆盖登录时间。
 */
class AccountLoginStateServiceTest {
    private TestAccountDb db;
    private AccountLoginStateService service;

    @BeforeEach
    void setUp() {
        db = new TestAccountDb();
        service = new AccountLoginStateService(db.loginStateService());
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void missingAccountHasNoIp() {
        assertNull(service.getLastLoginIp("no-such"));
    }

    @Test
    void recordLoginCreatesRowForNewAccount() {
        assertTrue(service.recordLogin("10000001", "203.0.113.1", 1_700_000_000_123L));

        AccountLoginStatePO state = db.selectLoginState("10000001");
        assertNotNull(state);
        assertEquals("203.0.113.1", state.getLastLoginIp());
        assertEquals(1_700_000_000_123L, state.getLastLoginTime());
        assertEquals(1_700_000_000_123L, state.getUpdatedAt());
        assertEquals("203.0.113.1", service.getLastLoginIp("10000001"));
    }

    @Test
    void recordLoginUpdatesExistingRow() {
        service.recordLogin("10000002", "203.0.113.2", 1000L);
        assertTrue(service.recordLogin("10000002", "203.0.113.3", 2000L));

        AccountLoginStatePO state = db.selectLoginState("10000002");
        assertEquals("203.0.113.3", state.getLastLoginIp());
        assertEquals(2000L, state.getLastLoginTime());
        assertEquals(2000L, state.getUpdatedAt());
    }

    @Test
    void loginWithoutIpKeepsIpAndUpdatesTime() {
        service.recordLogin("10000003", "198.51.100.7", 1000L);
        assertTrue(service.recordLoginWithoutIp("10000003", 3000L));

        AccountLoginStatePO state = db.selectLoginState("10000003");
        assertEquals("198.51.100.7", state.getLastLoginIp(), "内部代发/会话复用不得覆盖玩家原 IP");
        assertEquals(3000L, state.getLastLoginTime());
        assertEquals(3000L, state.getUpdatedAt());
    }

    @Test
    void loginWithoutIpCreatesRowWithNullIpWhenAbsent() {
        assertTrue(service.recordLoginWithoutIp("10000004", 4000L));

        AccountLoginStatePO state = db.selectLoginState("10000004");
        assertNotNull(state);
        assertNull(state.getLastLoginIp());
        assertEquals(4000L, state.getLastLoginTime());
        assertEquals(4000L, state.getUpdatedAt());
    }

    @Test
    void updateLastLoginIpKeepsLastLoginTimeAndWorksWhenAbsent() {
        service.recordLogin("10000005", "198.51.100.8", 5000L);
        long before = System.currentTimeMillis();
        assertTrue(service.updateLastLoginIp("10000005", "198.51.100.9"));
        AccountLoginStatePO state = db.selectLoginState("10000005");
        assertEquals("198.51.100.9", state.getLastLoginIp());
        assertEquals(5000L, state.getLastLoginTime(), "取档案等非登录动作不得改写 last_login_time");
        assertTrue(state.getUpdatedAt() >= before);

        assertTrue(service.updateLastLoginIp("10000006", "198.51.100.10"));
        AccountLoginStatePO created = db.selectLoginState("10000006");
        assertNotNull(created);
        assertEquals("198.51.100.10", created.getLastLoginIp());
        assertNull(created.getLastLoginTime());
    }

    @Test
    void repeatedIdenticalLoginStillReportsSuccess() {
        assertTrue(service.recordLogin("10000007", "203.0.113.7", 7000L));
        assertTrue(service.recordLogin("10000007", "203.0.113.7", 7000L),
                "同一毫秒同值重复登录（update 命中 0 变更）也必须返回成功，不能误判为无行");
        assertEquals("203.0.113.7", service.getLastLoginIp("10000007"));
        assertFalse(db.accountCount() > 0, "夹具未插入 account 行，仅验证登录态表本身");
    }
}
