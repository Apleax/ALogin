package xyz.apleax.ALogin.SQL.Service.Impl;

import com.baomidou.mybatisplus.solon.service.impl.ServiceImpl;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.SQL.Mapper.SkinLibraryMapper;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;

/**
 * 衣柜条目
 *
 * @author Apleax
 */
@Managed
public class ISkinLibraryServiceImpl extends ServiceImpl<SkinLibraryMapper, SkinLibraryPO>
        implements ISkinLibraryService {
}
