package com.zyd.game.paymentserver.audit;

/** 回调审计的写入口（只增不改）。 */
public interface PayCallbackLogStore {

    /** 追加一行；实现不得因为审计失败而让整笔回调失败（记录在日志里，不抛给渠道）。 */
    void append(PayCallbackLog log);
}
