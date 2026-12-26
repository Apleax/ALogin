package xyz.apleax.ALogin.SQL.Service.Impl;

import com.baomidou.mybatisplus.solon.service.impl.ServiceImpl;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.SQL.Mapper.AccountLoginStateMapper;
import xyz.apleax.ALogin.SQL.Service.IAccountLoginStateService;

/**
 * 账号登录态通用 CRUD 实现
 *
 * @author Apleax
 */
@Managed
public class IAccountLoginStateServiceImpl extends ServiceImpl<AccountLoginStateMapper, AccountLoginStatePO>
        implements IAccountLoginStateService {
}
