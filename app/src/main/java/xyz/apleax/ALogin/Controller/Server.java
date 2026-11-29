package xyz.apleax.ALogin.Controller;

import cn.dev33.satoken.stp.StpUtil;
import lombok.AllArgsConstructor;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.Result;
import org.noear.solon.validation.annotation.Valid;
import xyz.apleax.ALogin.POJO.ServerView;
import xyz.apleax.ALogin.Service.Agent.ServerRegistry;
import xyz.apleax.ALogin.Util.ApiResults;

import java.util.List;

/**
 * 服务器状态接口
 *
 * @author Apleax
 */
@Valid
@Controller
@AllArgsConstructor
@Mapping(path = "/api/web/server")
public class Server {
    private final ServerRegistry serverRegistry;

    @Mapping(path = "/List", method = MethodType.GET,
            name = "服务器列表",
            description = "查询已接入的服务器与其实时状态；每台带 available 表示是否可用，不可用时人数与 TPS/MSPT 为 null")
    public Result<List<ServerView>> List() {
        StpUtil.checkLogin();
        return ApiResults.ok(serverRegistry.list());
    }
}
