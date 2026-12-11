package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.rpc.crossserver.CrossServerHandler;

/**
 * 第二个测试玩法（活动 B）：与 {@link TestFeatureModule} 同形，只换 purpose 的来源属性与操作名后缀。
 *
 * <p><b>为什么要第二个模块</b>：设计文档的多 JVM 验收场景 1 要求「活动 A 与活动 B 在
 * <b>同一批节点</b>上路由全部精确命中」，也就是一个跨服宿主进程同时托管两个 purpose。
 * 宿主按 {@code ServiceLoader} 发现玩法、按 {@code purpose()} 各建一套运行时与 Actor 派发器，
 * 所以第二个 purpose 必须是一个真实存在的模块类 —— 拿配置伪造一个 purpose 会被宿主以
 * 「配置启用了 purpose 但没有对应模块」拒绝启动（这条校验本身是对的）。
 *
 * <p><b>为什么不进公共的 {@code META-INF/services}</b>：所有用例共用同一份测试 classpath，
 * 而宿主要求「发现的每个模块的 purpose 都必须在配置的 purposes 里」。把本模块写进公共 services 文件，
 * 会让只配了一个 purpose 的既有用例全部启动失败。本模块只在
 * {@code DualPurposeCrossServerTest} 为子进程额外追加的 classpath 目录里注册。
 */
public final class TestFeatureModuleB extends TestFeatureModule {

    /** 活动 B 的 purpose 来源属性（子进程必须显式转发，父进程的 {@code -D} 不会继承）。 */
    static final String PURPOSE_PROPERTY_B = "crossserver.test.purposeB";

    @Override
    protected String purposeProperty() {
        return PURPOSE_PROPERTY_B;
    }

    /**
     * 操作名整体加 {@code .b} 后缀。
     *
     * <p><b>为什么必须换名</b>：宿主把「一个进程里所有玩法的操作」登记进同一张表，
     * 撞名直接拒绝启动（{@code 操作名重复：e2e.ping}）。这不是缺陷 —— 调用方只给操作名，
     * 撞名时框架无法判断该交给哪个用途。真实玩法各用各的操作名，所以这里照抄该约束，
     * 而不是绕过它。
     */
    @Override
    public Map<String, CrossServerHandler> operations() {
        Map<String, CrossServerHandler> renamed = new LinkedHashMap<>();
        for (Map.Entry<String, CrossServerHandler> entry : super.operations().entrySet()) {
            renamed.put(entry.getKey() + ".b", entry.getValue());
        }
        return renamed;
    }
}