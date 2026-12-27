package xyz.apleax.ALogin.SQL.Service.Impl;

import com.baomidou.mybatisplus.solon.service.impl.ServiceImpl;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.PO.AccountTwoFactorPO;
import xyz.apleax.ALogin.SQL.Mapper.AccountTwoFactorMapper;
import xyz.apleax.ALogin.SQL.Service.IAccountTwoFactorService;

/**
 * 双因素验证凭据通用 CRUD 实现。
 *
 * @author Apleax
 */
@Managed
public class IAccountTwoFactorServiceImpl extends ServiceImpl<AccountTwoFactorMapper, AccountTwoFactorPO>
        implements IAccountTwoFactorService {
}
