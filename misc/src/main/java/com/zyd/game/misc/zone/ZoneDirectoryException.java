package com.zyd.game.misc.zone;

/**
 * 区服目录<b>自身不自洽</b>（重复 id、合服单元引用未知服、同一服属于两个单元……）。
 *
 * <p><b>为什么单独一个类型而不是裸 {@link IllegalArgumentException}</b>：
 * 目录来自持久化侧（管理后台/配置导入），它的错误与「调用方传错参数」是两类问题 ——
 * 前者要修数据，后者要修代码。分开之后，上层可以按类型决定「拒绝发布」还是「记一次调用错误」，
 * 而不必去匹配异常消息。
 *
 * <p><b>失败语义</b>：一律<b>抛</b>，不做「跳过坏数据继续」。跳过会让战区少一个服，
 * 而少一个服只在活动开始后被发现。
 */
public class ZoneDirectoryException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public ZoneDirectoryException(String message) {
        super(message);
    }
}
