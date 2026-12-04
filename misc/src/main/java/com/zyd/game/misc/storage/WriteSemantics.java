package com.zyd.game.misc.storage;

/**
 * <b>落库时怎么表达一次变更</b>：整值覆盖，还是只追加一条新记录。
 *
 * <p>它回答的是「重放安全不安全」这个问题：{@link #ABSOLUTE} 写的是当前状态，
 * 同一份快照写两次结果相同（幂等）；{@link #APPEND} 写的是历史事实，
 * 必须靠唯一键保证同一事实只存在一条，否则重试会重复记账。
 *
 * <p><b>没有「增量」这一种</b>（2026-12-03 用户定）：增量延迟刷需要「库 + 未落盘」合成读、
 * 失败时按组回并，等待与出错面都大；用户数据改走 {@link WriteMode#SNAPSHOT}，
 * 审计改走 {@link WriteMode#APPEND_ONLY}。
 */
public enum WriteSemantics {

    /** 写当前状态（整行/整值）；重放幂等。 */
    ABSOLUTE,

    /** 追加一条事实；必须靠唯一键保证重放不重复。 */
    APPEND
}
