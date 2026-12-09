package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import org.noear.solon.data.annotation.Transaction;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;
import xyz.apleax.ALogin.SQL.Service.ISkinService;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * 皮肤写库事务
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class SkinPersistenceService {
    private final IAccountService accountService;
    private final ISkinService skinService;
    private final ISkinLibraryService skinLibraryService;

    public SkinPersistenceService(@Ds("DataBase") IAccountService accountService,
                                  @Ds("DataBase") ISkinService skinService,
                                  @Ds("DataBase") ISkinLibraryService skinLibraryService) {
        this.accountService = accountService;
        this.skinService = skinService;
        this.skinLibraryService = skinLibraryService;
    }

    /**
     * 在同一事务内写入衣柜条目；{@code applyNow} 为真时同时更新当前生效的皮肤与账号档案。
     *
     * @return 新建条目的 id
     */
    @Transaction
    public long addLibraryItem(String account, UUID mcUuid, UUID skinUuid, String fileHash, String variant,
                               byte[] skinData, byte[] avatarSheet, List<GameProfile.Property> properties,
                               boolean applyNow) {
        SkinLibraryPO item = new SkinLibraryPO();
        item.setAccount(account);
        item.setSkinUuid(skinUuid);
        item.setFileHash(fileHash);
        item.setVariant(variant);
        item.setSkinImg(skinData);
        item.setAvatar(avatarSheet);
        item.setProperties(properties);
        item.setCreatedAt(System.currentTimeMillis());
        if (!skinLibraryService.save(item))
            throw new IllegalStateException("衣柜条目写入失败, account=" + account);
        if (applyNow) upsertSkinAndAccount(account, mcUuid, skinUuid, skinData, avatarSheet, properties);
        return item.getId();
    }

    /**
     * 在同一事务内写入皮肤与账号档案。
     *
     * @param account     账号
     * @param mcUuid      服务器内 UUID
     * @param skinUuid    MineSkin 返回的皮肤 UUID
     * @param skinData    皮肤图片字节
     * @param avatarSheet 头像贴图字节（16×8 PNG，由 skinData 生成；生成失败传 {@code null}）
     * @param properties  玩家档案
     */
    @Transaction
    public void writeSkinAndAccount(String account, UUID mcUuid, UUID skinUuid, byte[] skinData,
                                    byte[] avatarSheet, List<GameProfile.Property> properties) {
        upsertSkinAndAccount(account, mcUuid, skinUuid, skinData, avatarSheet, properties);
    }

    /**
     * 写入当前生效的皮肤行与账号档案，二者必须同事务
     */
    private void upsertSkinAndAccount(String account, UUID mcUuid, UUID skinUuid, byte[] skinData,
                                      byte[] avatarSheet, List<GameProfile.Property> properties) {
        boolean skinExists = skinService.exists(new LambdaQueryWrapper<SkinPO>()
                .eq(SkinPO::getMcUuid, mcUuid));

        // 显式 set：头像贴图生成失败时必须把库里的旧贴图一并置空，否则皮肤已换、头像还是旧的
        LambdaUpdateWrapper<SkinPO> updateWrapper = new LambdaUpdateWrapper<SkinPO>()
                .set(SkinPO::getSkinUuid, skinUuid)
                .set(SkinPO::getSkinImg, skinData)
                .set(SkinPO::getAvatar, avatarSheet)
                .eq(SkinPO::getMcUuid, mcUuid);
        boolean skinUpdated;
        if (skinExists) {
            skinUpdated = skinService.update(updateWrapper);
        } else {
            SkinPO newSkin = new SkinPO();
            newSkin.setMcUuid(mcUuid);
            newSkin.setSkinUuid(skinUuid);
            newSkin.setSkinImg(skinData);
            newSkin.setAvatar(avatarSheet);
            try {
                skinUpdated = skinService.save(newSkin);
            } catch (RuntimeException e) {
                if (!isDuplicateKey(e)) throw e;
                log.warn("皮肤并发上传撞唯一键，回退为 update: mcUuid={}", mcUuid);
                skinUpdated = skinService.update(updateWrapper);
            }
        }

        AccountPO updateAccount = new AccountPO();
        updateAccount.setProperties(properties);
        boolean accountUpdated = accountService.update(updateAccount,
                new LambdaUpdateWrapper<AccountPO>().eq(AccountPO::getAccount, account));

        if (!skinUpdated || !accountUpdated)
            throw new IllegalStateException("皮肤数据写入失败, skinUpdated=" + skinUpdated
                    + ", accountUpdated=" + accountUpdated);
    }

    /**
     * 判断异常链中是否含唯一键冲突：MySQL 1062、SQL Server 2601/2627，其余方言按 SQLState 23xxx 兜底。
     */
    public static boolean isDuplicateKey(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c instanceof SQLException sqlEx && isDuplicateEntry(sqlEx)) return true;
        return false;
    }

    /**
     * 单条 SQL 异常的唯一键冲突判定
     */
    private static boolean isDuplicateEntry(SQLException e) {
        int errorCode = e.getErrorCode();
        if (errorCode == 1062 || errorCode == 2601 || errorCode == 2627) return true;
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }
}
