package com.zyd.game.loginserver.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;

/** 对外 JSON 严格化：未知字段与重复字段都拒绝，避免 accountId 等字段被静默忽略。 */
@Configuration
public class JacksonConfig {

    @Bean
    public JsonMapperBuilderCustomizer strictLoginJson() {
        return builder -> builder.enable(
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                // 直接绑定 DTO 时不走树模型；必须在流式解析层开启重复字段检测。
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }
}
