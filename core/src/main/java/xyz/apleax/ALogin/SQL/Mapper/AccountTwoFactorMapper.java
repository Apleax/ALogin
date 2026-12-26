package xyz.apleax.ALogin.SQL.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import xyz.apleax.ALogin.PO.AccountTwoFactorPO;

/**
 * 已生效的双因素验证凭据。
 *
 * @author Apleax
 */
@Mapper
public interface AccountTwoFactorMapper extends BaseMapper<AccountTwoFactorPO> {
}
