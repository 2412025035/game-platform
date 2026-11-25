package com.zyd.game.misc.item;

import java.util.Optional;

/**
 * <b>物品定义查询</b>：按「类型 + 定义 id」取定义。
 *
 * <h2>为什么是接口</h2>
 * 定义来自配置（可能是配置表，也可能是测试用的内存表）。物品服务只需要「能不能查到」，
 * 不需要知道来源 —— 这样用例能不起库就验证校验逻辑，生产侧由组合根注入。
 *
 * <h2>返回 {@link Optional} 而不是 null</h2>
 * 「定义不存在」是<b>正常的业务结论</b>（配置漏了 / 版本不一致），调用方要把它变成
 * {@link ItemResult#DEFINE_NOT_EXIST} 回给发起方，而不是抛异常或 NPE。
 */
public interface ItemCatalog {

    /**
     * @return 定义；不存在时为空
     */
    Optional<ItemDefine> define(ItemType type, int defineId);
}
