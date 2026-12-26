package com.zyd.game.loginserver.env;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内全部环境的注册表：按路径 {@code {envId}} 解析环境。
 *
 * <p>非法 {@code envId}（非正整数、前导零、越界）返回 400 {@code INVALID_ENV_ID}；
 * 未配置的环境返回 404 {@code ENV_NOT_FOUND}。
 */
public final class LoginEnvironmentRegistry {

    private final Map<Integer, LoginEnvironment> byId;

    public LoginEnvironmentRegistry(Collection<LoginEnvironment> environments) {
        if (environments == null || environments.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个登录环境");
        }
        Map<Integer, LoginEnvironment> map = new LinkedHashMap<>();
        java.util.Set<String> redisTargets = new java.util.HashSet<>();
        for (LoginEnvironment env : environments) {
            if (env == null) {
                throw new IllegalArgumentException("环境列表不允许 null");
            }
            if (map.put(env.id(), env) != null) {
                throw new IllegalArgumentException("环境 id 重复：" + env.id());
            }
            if (env.properties() != null && env.properties().redis() != null) {
                com.zyd.game.loginserver.LoginProperties.Redis redis = env.properties().redis();
                String target = redis.host() + ":" + redis.port() + "/" + redis.database();
                if (!redisTargets.add(target)) {
                    throw new IllegalArgumentException("多个环境共用同一会话 Redis 逻辑库：" + target
                            + "；同实例必须配置不同的 database，避免会话串服");
                }
            }
        }
        this.byId = Collections.unmodifiableMap(map);
    }

    /**
     * 已配置环境（按配置顺序）。
     */
    public List<LoginEnvironment> all() {
        return new ArrayList<>(byId.values());
    }

    public Optional<LoginEnvironment> find(int envId) {
        return Optional.ofNullable(byId.get(envId));
    }

    /**
     * 解析路径里的环境 id。
     *
     * @throws ResponseStatusException 400 非法 id；404 环境未配置
     */
    public LoginEnvironment require(String rawEnvId) {
        if (rawEnvId == null || !rawEnvId.matches("[1-9][0-9]{0,9}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ENV_ID");
        }
        int envId;
        try {
            envId = Integer.parseInt(rawEnvId);
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ENV_ID");
        }
        LoginEnvironment env = byId.get(envId);
        if (env == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ENV_NOT_FOUND");
        }
        return env;
    }

    /**
     * 关闭全部环境；幂等，单个环境关闭失败不阻止其余环境。
     */
    public void close() {
        for (LoginEnvironment env : byId.values()) {
            try {
                env.close();
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass())
                        .warn("关闭环境失败：env={}", env.id(), e);
            }
        }
    }
}
