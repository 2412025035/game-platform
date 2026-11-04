package com.zyd.game.misc.warzone;

import java.util.List;

/**
 * 规则校验失败：携带<b>全部</b>失败项，而不是只报第一条。
 *
 * <p><b>为什么不在第一条就返回</b>：管理员改一份划分时通常一次错好几处（漏服 + 拆了合服单元）。
 * 只报第一条会让「改一次 → 再报一条 → 再改」循环好几轮，而每一轮都要重新走发布流程。
 *
 * <p><b>失败语义</b>：一律<b>抛</b>，不返回「尽力而为的部分结果」——
 * 部分结果一旦被发布出去，就变成一份「看起来能用」的错误划分。
 */
public class WarZoneRuleException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final transient List<WarZoneRuleViolation> violations;

    public WarZoneRuleException(List<WarZoneRuleViolation> violations) {
        super(describe(violations));
        this.violations = List.copyOf(violations);
    }

    /** 全部失败项（不可变）。 */
    public List<WarZoneRuleViolation> violations() {
        return violations;
    }

    /** 是否有某个失败码。 */
    public boolean has(ValidationCode code) {
        for (WarZoneRuleViolation violation : violations) {
            if (violation.code() == code) {
                return true;
            }
        }
        return false;
    }

    private static String describe(List<WarZoneRuleViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            // 空列表的「校验失败」不可诊断，宁可当场报出来。
            throw new IllegalArgumentException("WarZoneRuleException 必须至少携带一条失败项");
        }
        StringBuilder sb = new StringBuilder("战区规则校验失败（").append(violations.size()).append(" 项）：");
        for (int i = 0; i < violations.size(); i++) {
            if (i > 0) {
                sb.append("；");
            }
            sb.append(violations.get(i));
        }
        return sb.toString();
    }
}