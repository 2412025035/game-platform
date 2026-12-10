package com.zyd.game.gameserver.zone.merge;

import java.util.Objects;

/**
 * <b>一张服共有表的合服参与方</b>：声明「这张表叫什么、按什么规则合并、为什么」。
 *
 * <h2>为什么「为什么」是契约的一部分</h2>
 * 合服预检报表要打印给运维/策划看。只写「{@code guild} → COPY_WITH_UNIQUE_RENAME」，
 * 读的人无法判断「公会名冲突时加后缀」是不是业务想要的；写清「公会名在单元内唯一，
 * 冲突时加 {@code .S<区号>} 保留两个公会」才可复核。
 *
 * <h2>表名为什么必须全小写下划线</h2>
 * 云 RDS 有大小写敏感的实例（{@code lower_case_table_names=0}）。同一张表写成
 * {@code C_ZoneCounter} 与 {@code c_zonecounter} 会在那种实例上变成「表不存在」，
 * 而本地开发（Windows/大小写不敏感）一切正常 —— 所以校验放在登记期，不给运行期留机会。
 *
 * <p><b>并发</b>：实现必须不可变（注册表会在多线程读）。
 */
public interface ZoneMergeParticipant {

    /** 表名（<b>全小写下划线</b>）。 */
    String tableName();

    /** 合服规则。 */
    ZoneMergePolicy policy();

    /** 给人看的一句话业务说明（为什么用这条规则）。 */
    String describe();

    /**
     * 便捷工厂。
     *
     * @param tableName 表名（全小写下划线，登记时校验）
     * @param policy    合服规则
     * @param describe  业务说明（不能为空白）
     */
    static ZoneMergeParticipant of(String tableName, ZoneMergePolicy policy, String describe) {
        Objects.requireNonNull(policy, "policy 不能为 null");
        if (describe == null || describe.isBlank()) {
            throw new IllegalArgumentException("<ZoneMergeParticipant> describe 不能为空："
                    + "合服预检报表要靠它说明「为什么这么合」：table=" + tableName);
        }
        return new ZoneMergeParticipant() {
            @Override
            public String tableName() {
                return tableName;
            }

            @Override
            public ZoneMergePolicy policy() {
                return policy;
            }

            @Override
            public String describe() {
                return describe;
            }

            @Override
            public String toString() {
                return "ZoneMergeParticipant[" + tableName + " " + policy.name() + "]";
            }
        };
    }
}
