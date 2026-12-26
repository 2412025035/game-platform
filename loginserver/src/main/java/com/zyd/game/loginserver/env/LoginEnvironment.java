package com.zyd.game.loginserver.env;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.api.AuthIdCardController;
import com.zyd.game.loginserver.api.LoginController;
import com.zyd.game.loginserver.audit.GroupMetrics;
import com.zyd.game.loginserver.zone.PackageVisibility;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.redis.RedisNode;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个逻辑环境的完整运行时：独立配置、目录、会话 Redis、账号契约、渠道与包体规则，
 * 以及绑定该环境的 HTTP 处理器。
 *
 * <p>环境之间不共享可变状态；{@link #close()} 释放该环境的 Redis 节点与刷新调度。
 */
public final class LoginEnvironment {

    private final int id;
    private final LoginProperties properties;
    private final RedisNode sessionRedis;
    private final ZoneDirectory zoneDirectory;
    private final PackageVisibility packageVisibility;
    private final LoginController loginController;
    private final AuthIdCardController idCardController;
    private final GroupMetrics groupMetrics;
    private final Runnable closeAction;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public LoginEnvironment(int id, LoginProperties properties, RedisNode sessionRedis, ZoneDirectory zoneDirectory,
                            PackageVisibility packageVisibility, LoginController loginController,
                            AuthIdCardController idCardController, GroupMetrics groupMetrics, Runnable closeAction) {
        this.id = id;
        this.properties = properties;
        this.sessionRedis = sessionRedis;
        this.zoneDirectory = zoneDirectory;
        this.packageVisibility = packageVisibility;
        this.loginController = loginController;
        this.idCardController = idCardController;
        this.groupMetrics = groupMetrics;
        this.closeAction = closeAction;
    }

    public int id() {
        return id;
    }

    /**
     * 该环境合并后的生效配置（不含 environments 列表）。
     */
    public LoginProperties properties() {
        return properties;
    }

    public RedisNode sessionRedis() {
        return sessionRedis;
    }

    public ZoneDirectory zoneDirectory() {
        return zoneDirectory;
    }

    public PackageVisibility packageVisibility() {
        return packageVisibility;
    }

    public LoginController loginController() {
        return loginController;
    }

    public AuthIdCardController idCardController() {
        return idCardController;
    }

    /** 该环境的按组指标窗口（S1）；测试构造的环境可能为 null。 */
    public GroupMetrics groupMetrics() {
        return groupMetrics;
    }

    /**
     * 关闭该环境的资源；幂等。
     */
    public void close() {
        if (closed.compareAndSet(false, true) && closeAction != null) {
            closeAction.run();
        }
    }
}
