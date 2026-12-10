package com.zyd.game.gm.configparam;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * <b>运营参数一键发布的启动期一致性检查</b>：{@code gm.params.publish.enabled=true}
 * 必须同时 {@code gm.params.enabled=true}。
 *
 * <h2>为什么需要单独一个「永远生效」的配置类</h2>
 * {@link GmParamPublishConfig} 与控制器都以「两个键同时为 true」为条件注册 ——
 * 这保证了不会出现「接口在、但底层 bean 不在」的半可用状态，
 * 但也带来一个新问题：<b>只开发布、忘了开参数时，接口直接 404</b>，
 * 而 404 在本工程里表示「这个部署没开这个功能」，不是「你配错了」。
 * 所以这条检查必须放在一个不依赖那两个键的配置类里，在启动期就把话说清楚。
 *
 * <p><b>为什么直接失败而不是打印警告</b>：发布写的是永久生效的 base，
 * 「看起来开了、其实没开」比启动失败更容易造成误判（运维会以为配置已经推上去了）。
 *
 * <p><b>并发</b>：只在启动期执行一次。
 */
@Configuration
public class GmParamPublishRequirements {

    /** 发布开关的键（错误消息与文档用同一个字符串）。 */
    static final String PUBLISH_ENABLED = "gm.params.publish.enabled";

    /** 参数管理开关的键。 */
    static final String PARAMS_ENABLED = "gm.params.enabled";

    /**
     * 启动期检查两个开关的搭配。
     *
     * @param environment 环境（直接读键：这里不能依赖 {@code @ConfigurationProperties} bean，
     *                    因为那个 bean 本身就以「两个键都开」为条件）
     * @return 检查用的 runner（不做任何事，只在配置自相矛盾时抛异常）
     */
    @Bean
    public ApplicationRunner gmParamPublishRequirementCheck(Environment environment) {
        return args -> {
            boolean publish = Boolean.parseBoolean(environment.getProperty(PUBLISH_ENABLED, "false"));
            boolean params = Boolean.parseBoolean(environment.getProperty(PARAMS_ENABLED, "false"));
            if (publish && !params) {
                throw new IllegalStateException(
                        "已启用运营参数一键发布（" + PUBLISH_ENABLED + "=true），但没有启用运营参数管理（"
                                + PARAMS_ENABLED + "=true）。发布要读写同一批表（config_param /"
                                + " config_param_publish，都在 gm.params.jdbc.url 指的库里），"
                                + "请把两个开关一起打开；只开一个会让接口 404，看起来像路径写错");
            }
        };
    }
}
