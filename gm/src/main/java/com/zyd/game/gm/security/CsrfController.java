package com.zyd.game.gm.security;

import java.util.Map;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 取 CSRF 令牌的入口：前端启动时先 GET 一次，把 {@code XSRF-TOKEN} cookie 种下，
 * 之后的 POST/PUT/DELETE 才能带 {@code X-XSRF-TOKEN} 头。
 *
 * <p>只回令牌与头名，不回操作员或环境信息。令牌本身不是秘密（它会出现在每个请求头里），
 * 但它必须可被前端读取、不可被其它站点读取（见 {@link GmSecurityConfig#csrfTokenRepository}）。
 */
@RestController
public class CsrfController {

    @GetMapping("/api/gm/csrf")
    Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken(), "headerName", GmSecurityConfig.CSRF_HEADER);
    }
}
