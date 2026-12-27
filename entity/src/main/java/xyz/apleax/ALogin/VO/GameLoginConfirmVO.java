package xyz.apleax.ALogin.VO;

import lombok.Data;
import org.noear.solon.validation.annotation.NotBlank;

/**
 * 进服登录确认请求体（B2-1 / A06 修复）。
 * <p>
 * 前端落地页把玩家进服时拿到的临时 token 通过同源
 * {@code POST /api/web/account/GameLogin/Confirm} 提交，后端校验来源与登录态后
 * 才会把当前网页会话的 sessionToken 投递给该临时 token 对应的游戏连接。
 *
 * @author Apleax
 */
@Data
public class GameLoginConfirmVO {
    /**
     * 进服会话临时 token（登录服生成，5 分钟 TTL，用后删除）
     */
    @NotBlank(message = "进服会话 token 不能为空")
    private String token;
}
