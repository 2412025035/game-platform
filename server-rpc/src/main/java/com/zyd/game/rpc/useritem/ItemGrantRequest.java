package com.zyd.game.rpc.useritem;

import java.util.List;

/**
 * 发放请求：{@code user.item.grant}。
 *
 * <h2>为什么 {@code commandId} 由调用方给</h2>
 * 它是<b>命令身份</b>，服务端只用它判重，不生成也不改写。上游（GM 受理时）生成一次，
 * 之后每次重试都带同一个值 —— 那正是「重试不会重复发放」的唯一依据。
 * 服务端若在缺失时自己补一个 UUID，重试就变成一条新命令，判重永远查不到记录，
 * 多发不会报错、只会静默多发。
 *
 * <h2>为什么带 {@code operator}</h2>
 * 物品变更要能回答「谁让这条命令发生的」。GM 侧已经有认证会话，操作员由那里产生；
 * 服务端不校验身份（那是 GM 的职责），只把它记进审计流水 —— 少了这一列，
 * 事后追责只能追到「某台机器发过这条命令」。
 *
 * @param commandId 命令身份，1~64 个 {@code [A-Za-z0-9._:-]}，由调用方生成
 * @param userId    目标用户
 * @param reason    变更原因（{@code ItemChangeReason} 里的常量）
 * @param operator  操作员标识（GM 用户名）；空串 = 调用方没给（审计里会看出来）
 * @param items     要发放的物品（至少一项）
 * @param confirmation GM 预览确认上下文；{@code null} = 旧 v1 调用，按本次在线状态选择路径
 */
public record ItemGrantRequest(String commandId, long userId, String reason, String operator, List<Row> items,
                               ItemGrantConfirmation confirmation) {

    /** 经用户所有者直接写库存。 */
    public static final String PATH_INVENTORY = "INVENTORY";

    /** 不写离线库存，按既有规则投递待领邮件。 */
    public static final String PATH_MAIL = "MAIL";

    /** 旧五参构造：v1 兼容调用，没有固定路径与新鲜度上下文。 */
    public ItemGrantRequest(String commandId, long userId, String reason, String operator, List<Row> items) {
        this(commandId, userId, reason, operator, items, null);
    }

    /**
     * 单项上限。
     *
     * <p>为什么要有：线格式里的 {@code itemCount} 是攻击面 —— 不设上限，
     * 一个伪造的大数字会让对端在解码期就分配一个巨大的列表。100 远大于真实业务
     * （一次 GM 发放通常 1~10 项），却足够小到不值得利用。
     */
    public static final int MAX_ITEMS = 100;

    /** {@code commandId} 的 UTF-8 字节上限；与 {@code ItemChangeContext} 的字符上限同一量级。 */
    public static final int MAX_COMMAND_ID_BYTES = 64;

    /** {@code reason} 的 UTF-8 字节上限（{@code ItemChangeReason} 的常量都在 20 字节内）。 */
    public static final int MAX_REASON_BYTES = 32;

    /** {@code operator} 的 UTF-8 字节上限。 */
    public static final int MAX_OPERATOR_BYTES = 64;

    /**
     * 一项发放。
     *
     * <p>{@code type} 用 {@link com.zyd.game.misc.item.ItemType#storageName()} 的字符串
     * （{@code currency} / {@code prop}）而不是枚举序号：序号会随枚举重排静默改变含义，
     * 字符串要么匹配、要么在解码期报错。
     *
     * @param type     物品种类名
     * @param defineId 定义 id
     * @param amount   数量（必须为正；扣减走另一条命令）
     */
    public record Row(String type, int defineId, long amount) {
    }
}
