package com.zyd.game.gameserver.runtime;

import com.zyd.game.gameserver.user.UserExtension;

/**
 * @deprecated 已迁移到 {@link UserExtension}。本类只用于兼容尚未更新的外部
 *             {@code extension.yaml}；新配置请直接写
 *             {@code com.zyd.game.gameserver.user.UserExtension}。
 *
 *             <p>引擎会为每个配置条目创建独立实例，因此旧类名与新类名<b>不要同时登记</b>，
 *             否则会重复安装用户端口。下一个大版本可在确认部署清单全部更新后删除本壳。
 */
@Deprecated
public final class EngineRuntimeExtension extends UserExtension {

    public EngineRuntimeExtension(int id) {
        super(id);
    }
}
