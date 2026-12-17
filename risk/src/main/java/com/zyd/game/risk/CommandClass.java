package com.zyd.game.risk;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <b>声明一条指令（或整个监听器）的类型</b>。
 *
 * <h2>可以标在类上，也可以标在方法上</h2>
 * 标在<b>监听器类</b>上表示「本类所有指令的默认值」；标在<b>方法</b>上表示「这条指令的例外」。
 * 解析顺序：<b>方法级 &gt; 类级 &gt; 未分类</b>。
 * 绝大多数模块只需要在类上写一行，个别语义不同的方法再覆盖。
 *
 * <h2>为什么标在定义处，而不是维护一张全局配置表</h2>
 * 新增指令时，作者就在这个方法旁边；注解写在旁边，忘了会被覆盖用例当场判红。
 * 配置表分散在另一个文件里，加指令的人往往不知道它的存在。
 *
 * <h2>粗类型 + 细标签</h2>
 * {@link #value()} 是门禁/限频用的粗分类（{@link CommandType}，六类，很少变）；
 * {@link #tags()} 是给分析与埋点用的细标签（如 {@code trade}、{@code market}、{@code reward}），
 * 可以随时加，<b>不参与门禁判断</b>。
 *
 * <h2>缺省即错误</h2>
 * 运行期对未标注的指令按「放行」处理（fail-open，不能因漏标误伤玩家），
 * 但有一个覆盖全部监听器的用例会要求每个监听器类都显式标注。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface CommandClass {

    /** 粗分类（决定门禁与限频）。 */
    CommandType value();

    /** 细标签，仅用于分析与埋点，不参与门禁。 */
    String[] tags() default {};

    /**
     * 所属模块（可多个）。被禁用的模块，其指令在守卫处兜底拒绝。
     *
     * <p>通常写在类上，一次覆盖整个监听器；主门禁仍应在模块入口。
     */
    Feature[] features() default {};
}
