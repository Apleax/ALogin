package xyz.apleax.ALogin.SQL.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;

/**
 * 账号登录态
 *
 * @author Apleax
 */
@Mapper
public interface AccountLoginStateMapper extends BaseMapper<AccountLoginStatePO> {
}
