package com.zyd.game.misc.warzone.placement;

import java.util.List;

/**
 * 承载校验失败：携带<b>全部</b>失败项，而不是只报第一条。
 *
 * <p><b>为什么一次报全</b>：一次策略调整通常错好几处（两台机器都没装这个玩法、又有一个组被区间拆了）。
 * 只报第一条会让运维「改一次 → 再跑一次 → 又冒出一条」，而每一轮都要重新走一遍发布流程。
 *
 * <p><b>失败语义</b>：一律<b>抛</b>，不返回「尽力而为的部分承载方案」——
 * 部分方案一旦发布，就等于一半的组找不到主人。
 */
public class PlacementException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final transient List<PlacementViolation> violations;

    public PlacementException(List<PlacementViolation> violations) {
        super(describe(violations));
        this.violations = List.copyOf(violations);
    }

    /** 全部失败项（不可变）。 */
    public List<PlacementViolation> violations() {
        return violations;
    }

    /** 是否有某个原因码。 */
    public boolean has(PlacementCode code) {
        for (PlacementViolation violation : violations) {
            if (violation.code() == code) {
                return true;
            }
        }
        return false;
    }

    private static String describe(List<PlacementViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            throw new IllegalArgumentException("PlacementException 必须至少携带一条失败项");
        }
        StringBuilder sb = new StringBuilder("承载分片校验失败（").append(violations.size()).append(" 项）：");
        for (int i = 0; i < violations.size(); i++) {
            if (i > 0) {
                sb.append("；");
            }
            sb.append(violations.get(i));
        }
        return sb.toString();
    }
}
