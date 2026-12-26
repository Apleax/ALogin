package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.SQL.Service.IAccountLoginStateService;
import xyz.apleax.ALogin.Util.SqlErrors;

/**
 * 登录态读写：账号级一行，记录最近登录 IP 与最近成功登录时间。
 * <p>
 * 写路径采用 update 优先、无行再 insert、并发撞唯一键回退 update 的幂等 upsert，
 * 不依赖特定数据库方言的 upsert 语法。
 *
 * @author Apleax
 */
@Managed
public class AccountLoginStateService {
    private final IAccountLoginStateService loginStateService;

    public AccountLoginStateService(@Ds("DataBase") IAccountLoginStateService loginStateService) {
        this.loginStateService = loginStateService;
    }

    /**
     * 读取账号当前记录的最近登录 IP；无行或未记录时返回 {@code null}
     */
    public String getLastLoginIp(String account) {
        if (account == null) return null;
        AccountLoginStatePO state = loginStateService.getOne(new LambdaQueryWrapper<AccountLoginStatePO>()
                .select(AccountLoginStatePO::getLastLoginIp)
                .eq(AccountLoginStatePO::getAccount, account));
        return state == null ? null : state.getLastLoginIp();
    }

    /**
     * 记录一次成功登录：同时写最近登录 IP 与最近成功登录时间。
     */
    public boolean recordLogin(String account, String ip, long loginTime) {
        return upsert(account, ip, true, loginTime, loginTime);
    }

    /**
     * 记录一次成功登录但保留原有最近登录 IP（内部代发登录、同 IP 会话复用）。
     */
    public boolean recordLoginWithoutIp(String account, long loginTime) {
        return upsert(account, null, false, loginTime, loginTime);
    }

    /**
     * 只更新最近登录 IP（取玩家档案等非登录动作），不改最近成功登录时间。
     */
    public boolean updateLastLoginIp(String account, String ip) {
        return upsert(account, ip, true, null, System.currentTimeMillis());
    }

    private boolean upsert(String account, String ip, boolean updateIp, Long loginTime, long updatedAt) {
        LambdaUpdateWrapper<AccountLoginStatePO> update = new LambdaUpdateWrapper<AccountLoginStatePO>()
                .eq(AccountLoginStatePO::getAccount, account)
                .set(AccountLoginStatePO::getUpdatedAt, updatedAt);
        if (updateIp) update.set(AccountLoginStatePO::getLastLoginIp, ip);
        if (loginTime != null) update.set(AccountLoginStatePO::getLastLoginTime, loginTime);
        if (loginStateService.update(update)) return true;
        // 命中 0 行可能是同一毫秒内重复登录且各列值未变，需先确认行是否存在
        if (loginStateService.getById(account) != null) return true;

        AccountLoginStatePO state = new AccountLoginStatePO();
        state.setAccount(account);
        state.setLastLoginIp(updateIp ? ip : null);
        state.setLastLoginTime(loginTime);
        state.setUpdatedAt(updatedAt);
        try {
            return loginStateService.save(state);
        } catch (RuntimeException e) {
            if (!SqlErrors.isDuplicateKey(e)) throw e;
            return loginStateService.update(update) || loginStateService.getById(account) != null;
        }
    }
}
