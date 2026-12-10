package com.zyd.game.gm.tablerefresh;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * <b>读表刷库的启动期一致性检查</b>：{@code gm.table-reload.enabled=true} 必须同时
 * {@code gm.params.enabled=true}。
 *
 * <h2>为什么需要单独一个「永远生效」的配置类</h2>
 * {@link GmTableReloadConfig} 与控制器都以「两个键同时为 true」为条件注册 ——
 * 这保证了不会出现「接口在、但底层 bean 不在」的半可用状态，代价是
 * <b>只开刷库、忘了开参数时接口直接 404</b>，而 404 在本工程里表示「这个部署没开这个功能」，
 * 不是「你配错了」。所以这条检查放在不依赖那两个键的配置类里，在启动期把话说清。
 *
 * <p><b>为什么依赖参数库</b>：刷库记录 {@code table_reload_log} 写在平台库
 * （与运营参数发布记录同库），用的是 {@code gm.params.jdbc} 的池。
 *
 * <p><b>并发</b>：只在启动期执行一次。
 */
@Configuration
public class GmTableReloadRequirements {

    /** 刷库开关的键（错误消息与文档用同一个字符串）。 */
    static final String RELOAD_ENABLED = "gm.table-reload.enabled";

    /** 参数管理开关的键。 */
    static final String PARAMS_ENABLED = "gm.params.enabled";

    /**
     * 启动期检查两个开关的搭配。
     *
     * @param environment 环境（直接读键：这里不能依赖 {@code @ConfigurationProperties} bean，
     *                    因为那个 bean 本身就以「两个键都开」为条件）
     * @return 检查用的 runner（只在配置自相矛盾时抛异常）
     */
    @Bean
    public ApplicationRunner gmTableReloadRequirementCheck(Environment environment) {
        return args -> {
            boolean reload = Boolean.parseBoolean(environment.getProperty(RELOAD_ENABLED, "false"));
            boolean params = Boolean.parseBoolean(environment.getProperty(PARAMS_ENABLED, "false"));
            if (reload && !params) {
                throw new IllegalStateException(
                        "已启用读表刷库（" + RELOAD_ENABLED + "=true），但没有启用运营参数管理（"
                                + PARAMS_ENABLED + "=true）。刷库记录表 table_reload_log 在平台库里，"
                                + "用的是 gm.params.jdbc 的连接池；请把两个开关一起打开。"
                                + "只开一个会让接口 404，看起来像路径写错");
            }
        };
    }
}
