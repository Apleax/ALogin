package xyz.apleax.ALogin.PO;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.TypeHandler.BytesTypeHandler;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;

import java.util.List;
import java.util.UUID;

/**
 * 衣柜条目：一条玩家收藏的皮肤及其签名属性
 *
 * @author Apleax
 */
@Data
@TableName(value = "skin_library", autoResultMap = true)
@AllArgsConstructor
@NoArgsConstructor
public class SkinLibraryPO {
    /**
     * 雪花主键
     */
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;
    /**
     * 所属账号
     */
    private String account;
    /**
     * MineSkin 返回的皮肤 UUID
     */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID skinUuid;
    /**
     * 上传文件的 SHA-256 十六进制，用于同账号查重
     */
    private String fileHash;
    /**
     * CLASSIC / SLIM；存量迁移行为空
     */
    private String variant;
    /**
     * 64×64 皮肤原图
     */
    @TableField(typeHandler = BytesTypeHandler.class)
    private byte[] skinImg;
    /**
     * 16×8 头像贴图；为空时读路径现场生成
     */
    @TableField(typeHandler = BytesTypeHandler.class)
    private byte[] avatar;
    /**
     * textures 的 value/signature，切换时直接复用
     */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<GameProfile.Property> properties;
    /**
     * 创建时间（epoch 毫秒），衣柜按此排序
     */
    private Long createdAt;
}
