package com.zyd.game.gameserver.ops.mail;

/**
 * <b>一次投递的目标位置</b>：{@code userId} 反解出来的区号，以及它对应的库别名 / 物理库名。
 *
 * <p>把这三段一起带出来，是为了让「报告里写的库」与「实际连的库」是同一次解析的结果。
 * 若报告时再查一遍资源库，两次之间有人改了 {@code zoneconfig.UserDbAlias}，
 * 报告就会指向另一个库 —— 那种报告比没有报告更误导。
 *
 * @param originZoneId 原始区号（{@code userId} 的十进制前缀）
 * @param alias        逻辑库别名（{@code zoneconfig.UserDbAlias}，缺省 {@code user_z<originZoneId>}）
 * @param realName     物理库名（{@code logicdbsource.RealName}）
 * @param physicalName 物理实例名（{@code physicaldbsource.Name}）
 */
record MailRoute(int originZoneId, String alias, String realName, String physicalName) {

    @Override
    public String toString() {
        return "zone=" + originZoneId + " alias=" + alias + " db=" + realName;
    }
}
