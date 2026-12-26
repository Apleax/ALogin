package xyz.apleax.ALogin.SQL.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import xyz.apleax.ALogin.PO.TwoFactorEnrollmentPO;

/**
 * 待确认的 TOTP 密钥。
 *
 * @author Apleax
 */
@Mapper
public interface TwoFactorEnrollmentMapper extends BaseMapper<TwoFactorEnrollmentPO> {
}
