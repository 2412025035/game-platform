package com.zyd.game.misc.writebehind;

/**
 * <b>一条待打日志的通知</b>：刷库抽象只产出「发生了什么」，由宿主决定打 INFO 还是 WARN。
 *
 * <p><b>为什么不让公共层直接打日志</b>：{@code misc} 不绑定日志实现（这是它的既有边界），
 * 而且「该 WARN 还是 INFO」是运维口径，属于宿主。宿主的处置很简单：
 * {@code for (notice : drainNotices()) { notice.warning() ? log.warn : log.info } }。
 *
 * @param warning {@code true} = 配置有问题或已经积压，该按 WARN 打；{@code false} = 正常变化（INFO）
 * @param message 已经写好的一句话（含模块名与具体值，能直接定位）
 */
public record FlushNotice(boolean warning, String message) {
}
