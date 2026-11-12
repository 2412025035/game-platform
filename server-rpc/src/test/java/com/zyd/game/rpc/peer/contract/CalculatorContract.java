package com.zyd.game.rpc.peer.contract;

/**
 * 用例用的契约：<b>协议就是一个接口</b>。
 *
 * <p>它同时覆盖四种形态，因为这四种在框架里各有一条不同的路径：
 * 多参数 + 返回值（{@code add}）、字符串往返（{@code echo}）、{@code void}（{@code reset}）、
 * 两种失败（{@code boom} 抛异常 → {@code FAILED}；{@code rejected} 主动拒绝 → {@code REJECTED}）。
 *
 * <p>接口必须是 {@code public}：服务端的反射调用走的是「接口里声明的方法」，
 * 包内可见的接口在别的包（{@code PeerBindings}）里调不动 —— 真实契约也应当是公开的。
 */
@PeerContract("test.calc")
public interface CalculatorContract {

    int add(int left, int right);

    String echo(String text);

    void reset();

    int boom();

    int rejected();
}
