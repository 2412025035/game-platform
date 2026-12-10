package com.zyd.game.gameserver.admin;

import java.util.Map;
import java.util.Optional;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.module.activity.config.GameplayConfigCache;
import com.zyd.game.gameserver.module.activity.config.GameplayConfigDb;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * {@code config_version [family]}：打印玩法配置各族<b>当前生效的版本号</b>（只读）。
 *
 * <p><b>它解决什么问题</b>：客户端重连时上报自己缓存的 {@code (族, 版本)}，服务端据此决定要不要下发内容。
 * 这条命令让「服务端认为的版本是多少」变得可见 —— 没有它，客诉「我拿到的是旧配置」只能靠猜：
 * 是客户端没更新、是服务端没刷、还是发布根本没生效？
 *
 * <p><b>为什么放在 GM 通道而不是新开一条客户端命令</b>：客户端协议（cmd 与载荷格式）属于
 * 外部工程的 {@code .proto}，本工程不维护它；在协议定下来之前，先让运维能查版本，
 * 比先发明一条「只有服务端认识」的线上命令安全得多。
 *
 * <p><b>未启用时的应答</b>：明确写 {@code gameplayConfig=disabled} 并给出怎么启用
 * （{@code -D} 键名）。把它折成「0 个族」会让人以为发布没生效。
 *
 * <p><b>并发</b>：只读缓存的 {@code volatile} 快照；不锁、不碰库（{@code content} 除外，
 * 而这条命令不读内容）。
 */
class AdminHandler_ConfigVersion extends AdminHandler {

    /** 命令字（线上契约，不要改）。 */
    static final String COMMAND = "config_version";

    AdminHandler_ConfigVersion(String description) {
        super(description);
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        Optional<GameplayConfigCache> cache;
        try {
            cache = gameplayConfig();
        } catch (RuntimeException e) {
            // 配置链没起来时也要能回包：这条命令是排查「配置到底加载了没」的入口。
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                    "configCaches=notInitialized（配置链还没跑到 ActivityConfigInitial）：" + e.getMessage(),
                    event.session);
            return;
        }
        if (cache.isEmpty()) {
            sendAdminResponse(AdminResultCode.SUCCESS,
                    "gameplayConfig=disabled（没有配置 " + GameplayConfigDb.CONFIG_PATH_PROPERTY
                            + "，玩法配置库未启用）", event.session);
            return;
        }
        String family = firstArg(event.cmdArgs);
        GameplayConfigCache gameplay = cache.get();
        if (family != null) {
            Optional<GameplayConfigVersion> version = gameplay.version(family);
            if (version.isEmpty()) {
                sendAdminResponse(AdminResultCode.SUCCESS,
                        "gameplayConfig=no_such_family family=" + family
                                + "（缓存里没有这一族：族名拼错，或这一族从未发布过）"
                                + "\nstatus=" + gameplay.status(), event.session);
                return;
            }
            sendAdminResponse(AdminResultCode.SUCCESS,
                    version.get().summary() + "\nstatus=" + gameplay.status(), event.session);
            return;
        }
        Map<String, GameplayConfigVersion> versions = gameplay.versions();
        StringBuilder text = new StringBuilder(128 + versions.size() * 96);
        text.append("gameplayConfig=families=").append(versions.size());
        for (GameplayConfigVersion version : versions.values()) {
            text.append('\n').append(version.summary());
        }
        if (versions.isEmpty()) {
            text.append("（库里还没有任何族发布过：先发布一族再来看）");
        }
        text.append("\nstatus=").append(gameplay.status());
        sendAdminResponse(AdminResultCode.SUCCESS, text.toString(), event.session);
    }

    /**
     * 玩法配置缓存（生产实现见 {@link ActivityConfigCaches#gameplayConfig()}）。
     *
     * <p><b>为什么留一个可覆写的方法</b>：{@code ActivityConfigCaches} 是进程单例，初始化要跑完整条配置链
     * （连库、起调度器）；用例里起不来。留一个实例方法，用例才能在不碰全局状态的前提下
     * 断言「未启用 / 没有这一族 / 正常」三条分支。
     */
    Optional<GameplayConfigCache> gameplayConfig() {
        return ActivityConfigCaches.gameplayConfig();
    }

    private static String firstArg(String[] cmdArgs) {
        if (cmdArgs == null || cmdArgs.length == 0) {
            return null;
        }
        String value = cmdArgs[0];
        return value == null || value.isBlank() ? null : value.trim();
    }
}
