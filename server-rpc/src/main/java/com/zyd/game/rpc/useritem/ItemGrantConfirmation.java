package com.zyd.game.rpc.useritem;

/**
 * GM 二次确认后的首执⾏上下文。
 *
 * <p>它不是通用乐观锁，也不是持久化修订：只用于第一笔真正派发前发现“预览之后同用户
 * 库存或物品定义已经变化”。重试时 {@code checkFreshness=false}，但仍必须携带同一个
 * {@code deliveryPath}，防止在线状态变化把库存命令改写成邮件（或反过来）。
 *
 * @param deliveryPath     {@link ItemGrantRequest#PATH_INVENTORY} / {@link ItemGrantRequest#PATH_MAIL}
 * @param cacheInstanceId  预览时的所有者缓存实例；邮件路径为空
 * @param cacheRevision    预览时的缓存修订；邮件路径为 0
 * @param definitionDigest 预览时相关定义摘要；邮件路径为空
 * @param checkFreshness   是否在首次执行前复核；已经派发过的重试为 false
 */
public record ItemGrantConfirmation(String deliveryPath, String cacheInstanceId, long cacheRevision,
                                    String definitionDigest, boolean checkFreshness) {

    public ItemGrantConfirmation {
        if (!ItemGrantRequest.PATH_INVENTORY.equals(deliveryPath)
                && !ItemGrantRequest.PATH_MAIL.equals(deliveryPath)) {
            throw new IllegalArgumentException("未知投递路径：" + deliveryPath);
        }
        if (cacheRevision < 0) {
            throw new IllegalArgumentException("cacheRevision 不能为负：" + cacheRevision);
        }
    }

    public static ItemGrantConfirmation retry(String deliveryPath) {
        return new ItemGrantConfirmation(deliveryPath, "", 0L, "", false);
    }
}
