package xyz.apleax.ALogin.SQL.Service.Impl;

import com.baomidou.mybatisplus.solon.service.impl.ServiceImpl;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.PO.TwoFactorEnrollmentPO;
import xyz.apleax.ALogin.SQL.Mapper.TwoFactorEnrollmentMapper;
import xyz.apleax.ALogin.SQL.Service.ITwoFactorEnrollmentService;

/**
 * 待确认 TOTP 密钥通用 CRUD 实现。
 *
 * @author Apleax
 */
@Managed
public class ITwoFactorEnrollmentServiceImpl extends ServiceImpl<TwoFactorEnrollmentMapper, TwoFactorEnrollmentPO>
        implements ITwoFactorEnrollmentService {
}
