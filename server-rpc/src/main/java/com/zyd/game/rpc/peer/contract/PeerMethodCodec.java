package com.zyd.game.rpc.peer.contract;

/**
 * <b>一个契约方法的编解码</b>：把「方法参数」与「返回值」换成字节，以及反过来。
 *
 * <p><b>为什么按方法一个 codec，而不是按类型自动推导</b>：自动推导只能覆盖「基础类型 + 集合」这种
 * 有限集合，一旦参数是业务对象就得靠反射猜字段 —— 而猜错的形态是「字段永远是默认值」，不报错。
 * 手写 codec 多花几行，换来的是：<b>线格式就是这段代码</b>，改它必须改这里，评审能看见。
 *
 * <p><b>四个方法为什么都要有</b>：同一个 codec 两侧都用 —— 调用方编码请求、解返回值；
 * 服务端解请求、编码返回值。只写一半的实现会让「客户端能编码、服务端解不开」这种不对称缺陷
 * 一直到联调才暴露。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>{@link #decodeRequest} 返回的数组长度与元素类型必须与方法的形参一一对应
 *       （基础类型用装箱值，反射调用时自动拆箱）；</li>
 *   <li>{@code void} 方法：{@link #decodeReply} 永远不会被调用，但仍要实现（返回 {@code null}）；</li>
 *   <li>实现必须<b>无状态、线程安全</b>（同一 codec 会被不同会话的 lane 并发调用）；</li>
 *   <li>负载非法时抛 {@link IllegalArgumentException}（会被折成 {@code FAILED}，消息带原因）。</li>
 * </ul>
 */
public interface PeerMethodCodec {

    /** 调用方：参数 → 负载。 */
    byte[] encodeRequest(Object[] arguments);

    /** 服务端：负载 → 参数（长度与形参一一对应）。 */
    Object[] decodeRequest(byte[] payload);

    /** 服务端：返回值 → 负载（{@code void} 方法传 {@code null}）。 */
    byte[] encodeReply(Object result);

    /** 调用方：负载 → 返回值（{@code void} 方法不会被调用）。 */
    Object decodeReply(byte[] payload);
}
