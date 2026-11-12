package com.zyd.game.rpc.peer;

/**
 * 互调结论（与 {@code peer.proto} 的 {@code PeerCallReply.Status} 一一对应）。
 *
 * <p><b>为什么服务端与客户端共用一个枚举</b>：它描述的是「对端给了什么结论」，两端理解必须一致；
 * 各写一份只会让映射多一处漂移点。
 */
public enum PeerStatus {

    /** 处理器成功。 */
    OK,

    /** 对端按业务规则拒绝（{@link PeerCallReply#reason()} 是机器可读原因）。 */
    REJECTED,

    /** 对端没注册这个操作（部署缺件 / 操作名拼错）。 */
    UNSUPPORTED,

    /** 请求本身不合法（空 operation / 缺对端要求的 context）。 */
    INVALID_ARGUMENT,

    /** 处理器抛异常（{@link PeerCallReply#message()} 带类型与原因）。 */
    FAILED
}
