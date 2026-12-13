package com.zyd.game.gameserver.user.item;

import java.util.UUID;

/** 本进程物品缓存实例标识；重启/重装后变化，不是持久化修订。 */
final class ItemRuntimeIds {

    private static final String INSTANCE = UUID.randomUUID().toString();

    private ItemRuntimeIds() {
    }

    static String cacheInstanceId(SnapshotItemStore store) {
        // 同一 JVM 的物品运行期只有一个 SnapshotItemStore；若测试安装多个实例，
        // 仍以 store 身份区分，避免不同缓存被当成同一份预览上下文。
        return INSTANCE + ":" + Integer.toHexString(System.identityHashCode(store));
    }
}
