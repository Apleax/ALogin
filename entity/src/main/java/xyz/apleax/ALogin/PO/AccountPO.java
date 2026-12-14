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
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;

import java.util.List;
import java.util.UUID;

/**
 * 与数据库交互的账号PO
 *
 * @author Apleax
 */
@Data
@TableName(value = "account", autoResultMap = true)
@AllArgsConstructor
@NoArgsConstructor
public class AccountPO {
    /**
     * 雪花主键（与表结构无 AUTO_INCREMENT 匹配，见 SQL 模板）
     */
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;
    /**
     * 账号
     */
    private String account;
    /**
     * 使用的加密算法
     */
    private String algorithm;
    /**
     * 密码哈希使用的 pepper 版本；NULL=旧哈希无 pepper
     */
    private Integer pepperVersion;
    /**
     * 用户头像存储路径
     */
    private String avatar;
    /**
     * 绑定qq时间
     */
    private Long bindQqAccountTime;
    /**
     * 邮箱
     */
    private String email;
    /**
     * 服务器内uuid
     */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID mcUuid;
    /**
     * 玩家档案
     */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<GameProfile.Property> properties;
    /**
     * 昵称
     */
    private String nickName;
    /**
     * 密码
     */
    private String password;
    /**
     * 绑定的QQ号
     */
    private Long qqAccount;
    /**
     * 注册时间
     */
    private Long registrationTime;
    /**
     * 盐值
     */
    private String salt;
    /**
     * 最后登录IP
     */
    private String lastLoginIp;
    /**
     * 最后修改昵称时间
     */
    private Long lastChangeNickNameTime;
    /**
     * 上次使用的昵称
     */
    private String previousName;
    /**
     * 正版 UUID（微软档案 UUID）
     */
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID premiumUuid;
    /**
     * 绑定时正版档案名称（仅用于展示）
     */
    private String premiumName;
    /**
     * 基岩版 XUID（Xbox 账号唯一 ID）
     */
    private String bedrockXuid;
    /**
     * 基岩版游戏名（仅用于展示）
     */
    private String bedrockName;
}