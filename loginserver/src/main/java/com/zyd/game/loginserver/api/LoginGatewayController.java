package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.rpc.account.UserRolesReply;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 登录网关 HTTP 入口：统一路径 {@code /login/{envId}/*}。
 *
 * <p>只做环境解析与委托；业务逻辑在每环境独立的 {@link LoginController} /
 * {@link AuthIdCardController} 中。旧路径 {@code /login/*} 已移除（返回 404）。
 * 非法 {@code envId} 返回 400 {@code INVALID_ENV_ID}；未配置环境返回 404 {@code ENV_NOT_FOUND}。
 */
@RestController
@RequestMapping("/login")
public class LoginGatewayController {

    private final LoginEnvironmentRegistry registry;

    public LoginGatewayController(LoginEnvironmentRegistry registry) {
        this.registry = registry;
    }

    @PostMapping("/{envId}/auth")
    public LoginResult auth(@PathVariable("envId") String envId,
                            @RequestBody(required = false) LoginRequest request,
                            jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).loginController().login(request, http);
    }

    @PostMapping("/{envId}/zones")
    public ZoneDirectoryView zones(@PathVariable("envId") String envId,
                                   @RequestBody(required = false) ZoneListRequest request,
                                   jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).loginController().zones(request, http);
    }

    @PostMapping("/{envId}/roles")
    public UserRolesReply roles(@PathVariable("envId") String envId,
                                @RequestBody(required = false) RoleListRequest request,
                                jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).loginController().roles(request, http);
    }

    @PostMapping("/{envId}/choose")
    public ChooseZoneResult choose(@PathVariable("envId") String envId,
                                   @RequestBody(required = false) ChooseZoneRequest request,
                                   jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).loginController().choose(request, http);
    }

    @PostMapping("/{envId}/challenge")
    public Map<String, Boolean> challenge(@PathVariable("envId") String envId,
                                          @RequestBody(required = false) ChallengeRequest request,
                                          jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).loginController().challenge(request, http);
    }

    @PostMapping("/{envId}/authIdCard")
    public AuthIdCardApiRequest.Result authIdCard(@PathVariable("envId") String envId,
                                                  @RequestBody(required = false) AuthIdCardApiRequest request,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        return registry.require(envId).idCardController().authIdCard(request, http);
    }
}
