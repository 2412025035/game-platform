package com.zyd.game.rpc.useritem;

import java.util.List;

import com.zyd.game.misc.item.ItemType;

/**
 * 物品快照应答。
 *
 * <p><b>{@code source} 为什么必须带上</b>：同一份数据可能来自「所有者内存里的当前值」
 * 或「持久化里的已落库值」。两者在在线玩家身上可能不同（有在途变更）。
 * 不带来源的话，GM 显示的库存和玩家看到的对不上时，没人能判断哪个是对的 ——
 * 也无法判断要不要让玩家重登。
 *
 * <p><b>{@code readAtMs} 为什么必须带上</b>：快照是「那一刻」的值。
 * 展示端要能说清「这是 3 分钟前的数据」，而不是让看的人以为它是实时的。
 *
 * @param userId   目标用户
 * @param source   数据来源：{@code store} = 持久化，{@code owner} = 所有者内存（当前未实现）
 * @param readAtMs 读取时刻（毫秒时间戳）
 * @param rows     物品行；没有物品时为空列表（<b>不代表</b>用户不存在，见包注释）
 */
public record ItemSnapshotReply(long userId, String source, long readAtMs, List<Row> rows) {

    /** 数据来源：持久化。 */
    public static final String SOURCE_STORE = "store";

    /** 单次快照的行数上限：防止一个异常用户让应答过大（解码端按它校验，不只靠服务端自觉）。 */
    public static final int MAX_ROWS = 4096;

    public ItemSnapshotReply {
        rows = rows == null ? List.of() : List.copyOf(rows);
    }

    /**
     * 一行持有。
     *
     * <p>用 {@link ItemType} 而不是字符串：两侧都依赖 {@code misc} 的共享模型，
     * 类型化能挡住「把道具写成货币」这类错误；线格式里仍然写 {@code storageName()}，
     * 所以改枚举常量名不会改协议，改 {@code storageName()} 才会 —— 那本来就需要数据迁移。
     *
     * @param type     种类
     * @param defineId 定义 id
     * @param amount   持有量
     */
    public record Row(ItemType type, int defineId, long amount) {
    }
}
