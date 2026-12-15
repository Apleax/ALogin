package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;

/**
 * Pepper 懒升级的共享写库组件（红队 A#1 修复）。
 * <p>
 * 用「本次验密读到的旧 password + salt + pepper_version」做 <b>CAS 守卫</b>：只有账号行仍是我们验密时
 * 看到的那一份旧哈希时才回写新哈希。0 行命中说明登录期间密码已被修改（典型是并发的
 * {@code ResetPassword} 已写入新密码），此时<b>放弃升级、保留新密码</b>，登录本身继续成功。
 * 写成功后才失效 AccountCache，保证下一次读取（网页/基岩/游戏指令共用）拿到新哈希。
 * <p>
 * 抽成独立组件的理由：{@link LoginServiceImpl} 与 {@code LoginCommand} 两处升级逻辑必须一致，
 * 且 {@code LoginServiceImpl} 是 Dami 主题实现类，不能新增同名 public 方法（Dami 按方法名派发）。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class PepperUpgradeWriter {
    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;

    public PepperUpgradeWriter(@Ds("DataBase") IAccountService accountService,
                               @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache) {
        this.accountService = accountService;
        this.accountCache = accountCache;
    }

    /**
     * CAS 升级密码哈希：{@code WHERE account=? AND password=? AND salt=? AND pepper_version [IS NULL | = ?]}。
     *
     * @param account               账号
     * @param expectedPassword      本次验密读到的旧 password（CAS 期望值）
     * @param expectedSalt          本次验密读到的旧 salt（CAS 期望值）
     * @param expectedPepperVersion 本次验密读到的旧 pepper 版本（null → IS NULL）
     * @param newPassword           新 password 哈希
     * @param newSalt               新 salt
     * @param newAlgorithm          新算法名（pepper 升级固定 {@code ARGON2}）
     * @param newPepperVersion      新 pepper 版本
     * @return {@code true}=命中 1 行并已失效 AccountCache；{@code false}=登录期间密码已被修改，未写任何东西
     */
    public boolean casUpgrade(String account, String expectedPassword, String expectedSalt,
                              Integer expectedPepperVersion, String newPassword, String newSalt,
                              String newAlgorithm, int newPepperVersion) {
        if (account == null || expectedPassword == null || expectedSalt == null) {
            log.warn("pepper 升级放弃：期望旧哈希缺失，account={}", account);
            return false;
        }
        LambdaUpdateWrapper<AccountPO> wrapper = new LambdaUpdateWrapper<AccountPO>()
                .set(AccountPO::getPassword, newPassword)
                .set(AccountPO::getSalt, newSalt)
                .set(AccountPO::getAlgorithm, newAlgorithm)
                .set(AccountPO::getPepperVersion, newPepperVersion)
                .eq(AccountPO::getAccount, account)
                .eq(AccountPO::getPassword, expectedPassword)
                .eq(AccountPO::getSalt, expectedSalt);
        if (expectedPepperVersion == null) {
            wrapper.isNull(AccountPO::getPepperVersion);
        } else {
            wrapper.eq(AccountPO::getPepperVersion, expectedPepperVersion);
        }
        boolean updated = accountService.update(wrapper);
        if (!updated) {
            log.info("登录期间密码已被修改，放弃 pepper 升级（保留新密码），account={}", account);
            return false;
        }
        accountCache.invalidate(account);
        return true;
    }
}
