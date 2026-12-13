package com.zyd.game.gameserver.user.item;

/**
 * 首次执行前的预览新鲜度上下文。
 *
 * @param cacheInstanceId  预览时的缓存实例
 * @param cacheRevision    预览时的缓存修订
 * @param definitionDigest 预览时相关定义摘要
 * @param checkFreshness   是否检查；重试必须为 false
 */
public record PreviewGuard(String cacheInstanceId, long cacheRevision, String definitionDigest,
                           boolean checkFreshness) {
}
