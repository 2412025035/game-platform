package com.zyd.game.tools.protogen;

/**
 * 一条生成期问题：<b>哪个文件 / 哪条消息</b>出了什么事。
 * <p>
 * 为什么不用异常逐条抛：协议里常常一次改坏好几处（漏回包、重号、标签写错），
 * 逐条抛会逼着使用者「改一处、跑一次」。这里收集成一份清单一次性打印，
 * 一轮就能改完。{@link #toString()} 直接进控制台，所以信息里必须带定位。
 */
final class ProtoProblem {

    private final String where;

    private final String message;

    ProtoProblem(String where, String message) {
        this.where = where;
        this.message = message;
    }

    @Override
    public String toString() {
        return where + ": " + message;
    }
}
