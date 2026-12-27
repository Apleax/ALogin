package xyz.apleax.ALogin.SQL.Service.Impl;

import com.baomidou.mybatisplus.solon.service.impl.ServiceImpl;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.PO.LoginThrottlePO;
import xyz.apleax.ALogin.SQL.Mapper.LoginThrottleMapper;
import xyz.apleax.ALogin.SQL.Service.ILoginThrottleService;

/**
 * @author Apleax
 */
@Managed
public class ILoginThrottleServiceImpl extends ServiceImpl<LoginThrottleMapper, LoginThrottlePO>
        implements ILoginThrottleService {
}
