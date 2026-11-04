package com.zyd.game.misc.warzone;

/**
 * 自动分组时「末组不足」的处置方式。
 *
 * <p><b>默认必须是 {@link #REJECT}</b>：自动策略悄悄丢掉几个服，是「活动开起来少了几组」这类
 * 事故最直接的来源，而且它在预览里看不出来（被丢的服不在任何组里）。
 * 真要丢，必须<b>显式配置</b> {@link #DROP}，并在预览的排除清单里逐个标出原因。
 */
public enum RemainderPolicy {

    /** 末组不足 {@code groupSize} 时拒绝发布（默认）。 */
    REJECT,

    /** 末组不足时把那几个服排除，并在预览里逐个标出（必须显式配置）。 */
    DROP
}