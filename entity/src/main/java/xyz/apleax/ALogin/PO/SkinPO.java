package xyz.apleax.ALogin.PO;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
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
 *
 *
 * @author Apleax
 */
@Data
@TableName(value = "skin", autoResultMap = true)
@AllArgsConstructor
@NoArgsConstructor
public class SkinPO {
    /**
     * 雪花主键（与表结构无 AUTO_INCREMENT 匹配，见 SQL 模板）
     */
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;
    /**
     * 服务器内uuid
     */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID mcUuid;
    /**
     * 皮肤数据
     */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID skinUuid;
    /**
     * 皮肤文件
     */
    @TableField(typeHandler = BytesTypeHandler.class)
    private byte[] skinImg;
    /**
     * 头像贴图缓存：16×8 PNG（左 8×8 头部正面 + 右 8×8 帽子层正面），由 {@link #skinImg} 生成；
     * 为空时读路径现场生成（见 AvatarRenderer）
     */
    @TableField(typeHandler = BytesTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private byte[] avatar;
    /**
     * 当前皮肤 textures 的 value/signature（原 account.properties）
     */
    @TableField(typeHandler = JacksonTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private List<GameProfile.Property> properties;
}
