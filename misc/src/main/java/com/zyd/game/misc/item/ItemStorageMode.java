package com.zyd.game.misc.item;

/**
 * <b>一种物品用哪种存储形态</b>（由定义声明，不能按行混用）。
 *
 * <h2>两种形态的差别是「要不要审计」，不是「余额存在哪」</h2>
 * <b>余额永远在 {@code user_item}（权威）</b>（2026-11-26 用户定案）。形态只决定
 * 「这次变更要不要另外记一条审计流水」：
 * <ul>
 *   <li>{@link #ROW}：只写余额 —— 读多写少、不需要逐条审计的物品（限量品、单物品兑换）；</li>
 *   <li>{@link #LEDGER}：余额 + 审计流水（{@code user_item_ledger}）—— 货币/积分这类
 *       需要完整审计、要能追扣到负数的物品。</li>
 * </ul>
 * 流水是账，单独保留、不汇总、不清理；余额表才是读路径与上限校验的依据。
 * 两者不一致时**不自动裁决**，以谁为准由写这段代码的人按业务判断。
 *
 * <p><b>为什么形态属于定义而不是运行时数据</b>：同一 {@code (UserId, ItemType, DefineId)}
 * 如果一部分行有审计、一部分没有，事后对账就分不清「这条变更本来不该记」还是「漏记了」。
 * 切换形态必须走数据迁移，不能靠改配置。
 */
public enum ItemStorageMode {

    /**
     * 只写余额（{@code user_item}）。
     *
     * <p>一次读一行，最快；单行条件更新能严格守住上限；没有逐条审计。
     */
    ROW("row"),

    /**
     * 余额 + 审计流水（{@code user_item} + {@code user_item_ledger}）。
     *
     * <p>每次变更在权威余额之外再追加一条流水，用来回答「这条命令当时改了什么、为什么」。
     * 流水只追加，不汇总、不清理。写入顺序与失败窗口见
     * {@code db/schema/12-platform-item.sql} 的注释。
     */
    LEDGER("ledger");

    private final String storageName;

    ItemStorageMode(String storageName) {
        this.storageName = storageName;
    }

    /** 配置里的写法。 */
    public String storageName() {
        return storageName;
    }

    /**
     * 解析配置值。
     *
     * @param text 配置里的写法（大小写不敏感）
     * @return 对应形态
     * @throws IllegalArgumentException 不认识的值；消息里列出可选值
     */
    public static ItemStorageMode of(String text) {
        if (text != null) {
            String normalized = text.trim();
            for (ItemStorageMode mode : values()) {
                if (mode.storageName.equalsIgnoreCase(normalized)) {
                    return mode;
                }
            }
        }
        throw new IllegalArgumentException("未知的存储形态「" + text + "」；可选值 row / ledger");
    }
}
