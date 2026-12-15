package xyz.apleax.ALogin.Service.Account;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 红队 A#1 修复：Pepper 懒升级的 CAS 守卫（真实 H2 + MyBatis-Plus SQL）。
 * <p>
 * 核心断言：CAS 只覆盖"仍是我们验密时读到的那份旧哈希"；并发 ResetPassword 已写入新密码时 0 行命中，
 * 新密码不被旧登录覆盖。写成功才失效 AccountCache。
 *
 * @author Apleax
 */
class PepperUpgradeWriterTest {
    private TestAccountDb db;
    private IAccountService accountService;
    private LoadingCache<String, AccountPO> accountCache;
    private PepperUpgradeWriter writer;

    @BeforeEach
    void setUp() {
        db = new TestAccountDb();
        accountService = db.accountService(null);
        // null 加载器：用于验证 invalidate 是否真的清掉了缓存项
        accountCache = Caffeine.newBuilder().maximumSize(16).build(key -> null);
        writer = new PepperUpgradeWriter(accountService, accountCache);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void upgradesWhenRowStillHoldsExpectedOldHash() {
        insertAccount("10000001", "oldHash", "oldSalt", null);
        accountCache.put("10000001", new AccountPO());

        assertTrue(writer.casUpgrade("10000001", "oldHash", "oldSalt", null,
                "newHash", "newSalt", "ARGON2", 1));

        AccountPO row = db.selectByAccount("10000001");
        assertEquals("newHash", row.getPassword());
        assertEquals("newSalt", row.getSalt());
        assertEquals("ARGON2", row.getAlgorithm());
        assertEquals(1, row.getPepperVersion());
        assertNull(accountCache.getIfPresent("10000001"), "CAS 命中后必须失效 AccountCache");
    }

    @Test
    void doesNotOverwriteNewPasswordWhenResetWinsRace() {
        insertAccount("10000002", "oldHash", "oldSalt", null);
        // 模拟并发 ResetPassword 先提交：password/salt/pepper_version 已全部换成新值
        db.exec("UPDATE account SET password='newPwHash', salt='newPwSalt', algorithm='ARGON2',"
                + " pepper_version=1 WHERE account='10000002'");

        // 旧登录带着"验密时读到的旧哈希"来做升级 → 0 行命中，放弃升级
        assertFalse(writer.casUpgrade("10000002", "oldHash", "oldSalt", null,
                "upgradeHash", "upgradeSalt", "ARGON2", 1));

        AccountPO row = db.selectByAccount("10000002");
        assertEquals("newPwHash", row.getPassword(), "已重置的新密码不得被旧登录覆盖");
        assertEquals("newPwSalt", row.getSalt());
        assertEquals(1, row.getPepperVersion());
    }

    @Test
    void casGuardsLaggingPepperVersion() {
        insertAccount("10000003", "h1", "s1", 1);
        // 另一个并发登录已经把它升到版本 2
        db.exec("UPDATE account SET password='h2', salt='s2', pepper_version=2 WHERE account='10000003'");

        assertFalse(writer.casUpgrade("10000003", "h1", "s1", 1, "h3", "s3", "ARGON2", 2),
                "期望旧版本已失效时必须 0 行命中");
        assertEquals("h2", db.selectByAccount("10000003").getPassword());
        assertEquals(2, db.selectByAccount("10000003").getPepperVersion());

        // 期望值仍匹配时可以正常升级
        insertAccount("10000004", "h1", "s1", 1);
        assertTrue(writer.casUpgrade("10000004", "h1", "s1", 1, "h2", "s2", "ARGON2", 2));
        AccountPO upgraded = db.selectByAccount("10000004");
        assertEquals("h2", upgraded.getPassword());
        assertEquals(2, upgraded.getPepperVersion());
    }

    @Test
    void refusesUpgradeWhenExpectedOldHashIsMissing() {
        insertAccount("10000005", "oldHash", "oldSalt", null);
        assertFalse(writer.casUpgrade("10000005", null, "oldSalt", null, "h", "s", "ARGON2", 1));
        assertEquals("oldHash", db.selectByAccount("10000005").getPassword());
    }

    private void insertAccount(String account, String password, String salt, Integer pepperVersion) {
        AccountPO po = new AccountPO();
        po.setAccount(account);
        po.setEmail(account + "@test.local");
        po.setNickName("n" + account);
        po.setPassword(password);
        po.setSalt(salt);
        po.setAlgorithm("SHA256");
        po.setRegistrationTime(System.currentTimeMillis() / 1000);
        po.setMcUuid(UUID.randomUUID());
        po.setPepperVersion(pepperVersion);
        assertEquals(1, db.mapper().insert(po));
    }
}
