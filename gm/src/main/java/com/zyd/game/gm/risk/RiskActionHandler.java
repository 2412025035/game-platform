package com.zyd.game.gm.risk;

import java.util.Set;

/**
 * <b>动作执行端口</b>：把「决定」变成对玩家的实际副作用。
 *
 * <h2>为什么它是额外的、可失败的</h2>
 * 决策面写 {@code risk_action} 流水与审核线索是「决定」，执行端是「结果」：
 * 执行失败<b>不回滚</b>流水（否则「决定过」这件事就丢了），而是再补一行带
 * {@code result=} 的流水。两件事分开记录，才能回答「谁决定的、谁执行的、成没成」。
 *
 * <h2>默认实现</h2>
 * {@link #NONE} 不支持任何动作：没有接入执行端的部署行为与现在完全一样，只记流水。
 *
 * <h2>实现约束</h2>
 * 必须快速、可重入、不抛异常（抛了也会被调用方兜住并记成失败）；
 * 只做一件事，做完返回明确的结果。
 */
public interface RiskActionHandler {

    /** 支持的动作（{@code supports()} 之外的动作不会被下发到这里）。 */
    Set<RiskActionType> supports();

    /** 执行；返回是否生效。 */
    ActionResult apply(RiskActionRequest request);

    /** 默认：什么也不执行（只记流水）。 */
    RiskActionHandler NONE = new RiskActionHandler() {
        @Override
        public Set<RiskActionType> supports() {
            return Set.of();
        }

        @Override
        public ActionResult apply(RiskActionRequest request) {
            return ActionResult.notSupported("未接入执行端");
        }
    };
}
