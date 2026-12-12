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
 * @param userId        目标用户
 * @param source        数据来源：{@link #SOURCE_OWNER} = 所有者进程的一致内存快照；
 *                      {@link #SOURCE_STORE} = 未提供版本化快照的仓储读取（兼容路径）
 * @param readAtMs      读取时刻（毫秒时间戳）
 * @param revision      当前所有者进程内的快照版本；{@code null} = 该来源不提供版本。
 *                      <b>不是跨重启持久化修订号</b>：缓存加载从 0 开始，淘汰/重启会重置
 * @param revisionScope 版本口径：{@link #REVISION_SCOPE_CACHE} 或 {@code null}（无版本）
 * @param online        查询时是否在线；{@code null} = 本入口未提供在线判定
 * @param userExists    用户主数据是否存在；{@code null} = 未查询/无法判定，
 *                      <b>不能</b>把 null 当成 false。物品行为空与用户不存在仍是两件事
 * @param rows          物品行；没有物品时为空列表（<b>不代表</b>用户不存在，见 userExists）
 */
public record ItemSnapshotReply(long userId, String source, long readAtMs, Long revision,
                                String revisionScope, Boolean online, Boolean userExists,
                                List<Row> rows) {

    /** 数据来源：版本化所有者快照（包含尚未落库的内存变更）。 */
    public static final String SOURCE_OWNER = "owner";

    /** 兼容来源：只知道经 ItemStore 读取，不能承诺版本或跨类型同一快照。 */
    public static final String SOURCE_STORE = "store";

    /** {@link #revision} 是当前所有者进程的缓存版本，不是数据库持久化修订。 */
    public static final String REVISION_SCOPE_CACHE = "cache";

    /** 单次快照的行数上限：防止一个异常用户让应答过大（解码端按它校验，不只靠服务端自觉）。 */
    public static final int MAX_ROWS = 4096;

    /** 旧四参形状：没有修订号、在线状态与用户存在性；新入口应尽量使用完整构造。 */
    public ItemSnapshotReply(long userId, String source, long readAtMs, List<Row> rows) {
        this(userId, source, readAtMs, null, null, null, null, rows);
    }

    public ItemSnapshotReply {
        rows = rows == null ? List.of() : List.copyOf(rows);
        if (revision != null && revision < 0) {
            throw new IllegalArgumentException("revision 不能为负：" + revision);
        }
        if (revision != null && revisionScope == null) {
            throw new IllegalArgumentException("带 revision 时必须同时给 revisionScope，避免误当成持久化修订");
        }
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
