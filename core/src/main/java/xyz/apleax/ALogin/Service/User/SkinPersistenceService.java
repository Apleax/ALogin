package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import org.noear.solon.data.annotation.Transaction;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.ISkinLibraryService;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.Util.SqlErrors;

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
    private final ISkinService skinService;
    private final ISkinLibraryService skinLibraryService;

    public SkinPersistenceService(@Ds("DataBase") ISkinService skinService,
                                  @Ds("DataBase") ISkinLibraryService skinLibraryService) {
        this.skinService = skinService;
        this.skinLibraryService = skinLibraryService;
    }

    /**
     * 在同一事务内写入衣柜条目；{@code applyNow} 为真时同时更新当前生效的皮肤及其属性。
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
        if (applyNow) upsertSkin(mcUuid, skinUuid, skinData, avatarSheet, properties);
        return item.getId();
    }

    /**
     * 在同一事务内写入当前生效皮肤与其 textures 属性。
     *
     * @param mcUuid      服务器内 UUID
     * @param skinUuid    MineSkin 返回的皮肤 UUID
     * @param skinData    皮肤图片字节
     * @param avatarSheet 头像贴图字节（16×8 PNG，由 skinData 生成；生成失败传 {@code null}）
     * @param properties  玩家档案
     */
    @Transaction
    public void writeSkin(UUID mcUuid, UUID skinUuid, byte[] skinData,
                          byte[] avatarSheet, List<GameProfile.Property> properties) {
        upsertSkin(mcUuid, skinUuid, skinData, avatarSheet, properties);
    }

    /**
     * 写入当前生效的皮肤行（属性随皮肤行保存）
     */
    private void upsertSkin(UUID mcUuid, UUID skinUuid, byte[] skinData,
                            byte[] avatarSheet, List<GameProfile.Property> properties) {
        boolean skinExists = skinService.exists(new LambdaQueryWrapper<SkinPO>()
                .eq(SkinPO::getMcUuid, mcUuid));

        // avatar/properties 标了 updateStrategy=ALWAYS：贴图生成失败时也必须把库里的旧贴图置空
        SkinPO patch = new SkinPO();
        patch.setSkinUuid(skinUuid);
        patch.setSkinImg(skinData);
        patch.setAvatar(avatarSheet);
        patch.setProperties(properties);
        LambdaUpdateWrapper<SkinPO> updateWrapper = new LambdaUpdateWrapper<SkinPO>()
                .eq(SkinPO::getMcUuid, mcUuid);
        boolean skinUpdated;
        if (skinExists) {
            skinUpdated = skinService.update(patch, updateWrapper);
        } else {
            SkinPO newSkin = new SkinPO();
            newSkin.setMcUuid(mcUuid);
            newSkin.setSkinUuid(skinUuid);
            newSkin.setSkinImg(skinData);
            newSkin.setAvatar(avatarSheet);
            newSkin.setProperties(properties);
            try {
                skinUpdated = skinService.save(newSkin);
            } catch (RuntimeException e) {
                if (!isDuplicateKey(e)) throw e;
                log.warn("皮肤并发上传撞唯一键，回退为 update: mcUuid={}", mcUuid);
                skinUpdated = skinService.update(patch, updateWrapper);
            }
        }

        if (!skinUpdated) throw new IllegalStateException("皮肤数据写入失败, skinUpdated=false");
    }

    /**
     * 判断异常链中是否含主键/唯一键冲突（方言判定见 {@link SqlErrors#isDuplicateKey(Throwable)}）。
     */
    public static boolean isDuplicateKey(Throwable t) {
        return SqlErrors.isDuplicateKey(t);
    }
}
