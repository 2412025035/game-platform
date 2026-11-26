package com.zyd.game.gm.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

/**
 * 摘要工具的输出必须是配置能吃下去、框架能校验通过的那一种。
 *
 * <p>这条用例守的是一个很容易「看起来没问题」的退化：如果哪天有人把编码器换成
 * 不带前缀的实现，输出就变成裸的 {@code $2a$...}，配置校验会拒绝启动 ——
 * 而那时代码看起来完全正常，只是「工具输出的格式变了」。
 */
class GmPasswordHashTest {

    @Test
    void producesBcryptHashWithPrefix() {
        String hash = GmPasswordHash.hashOf("s3cret");

        assertTrue(hash.startsWith("{bcrypt}$2a$"),
                "配置校验要求带编码前缀，输出形如 {bcrypt}$2a$...，实际：" + hash);
        assertFalse(hash.contains("s3cret"), "摘要里不能出现明文");
    }

    @Test
    void producedHashVerifiesAgainstThePassword() {
        String hash = GmPasswordHash.hashOf("s3cret");

        assertTrue(PasswordEncoderFactories.createDelegatingPasswordEncoder().matches("s3cret", hash),
                "工具生成的摘要必须能被框架校验通过，否则运维照文档配了也登不进去");
    }
}
