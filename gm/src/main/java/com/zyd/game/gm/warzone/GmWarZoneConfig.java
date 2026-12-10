package com.zyd.game.gm.warzone;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 战区工作台的装配：<b>只在 {@code gm.warzone.enabled=true} 时创建</b>。
 *
 * <p><b>开启后缺 {@code control.host}/{@code control.port} 直接失败</b>：没有控制面地址时
 * 页面能打开、按钮能点，但每个请求都失败 —— 那比「功能没开」更难查。
 */
@Configuration
@EnableConfigurationProperties(GmWarZoneProperties.class)
@ConditionalOnProperty(name = "gm.warzone.enabled", havingValue = "true")
public class GmWarZoneConfig {

    @Bean(destroyMethod = "close")
    public WarZoneControl warZoneControl(GmWarZoneProperties properties) {
        GmWarZoneProperties.Control control = properties.control();
        if (control == null || control.host() == null || control.host().isBlank()) {
            throw new IllegalStateException("已开启 GM 战区工作台（gm.warzone.enabled=true），但没有配置 "
                    + "gm.warzone.control.host；页面能开、每个请求都会失败，不如一开始就拒绝启动。"
                    + "要么配好控制面地址，要么显式设置 gm.warzone.enabled=false");
        }
        if (control.port() <= 0 || control.port() > 65535) {
            throw new IllegalStateException("gm.warzone.control.port 越界（1..65535）：" + control.port());
        }
        return new PeerWarZoneControl(control.host(), control.port(), properties.deadlineMs());
    }

    @Bean
    public GmWarZoneService gmWarZoneService(WarZoneControl warZoneControl, GmWarZoneProperties properties) {
        return new GmWarZoneService(warZoneControl, properties.historyLimit());
    }
}
