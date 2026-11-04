package com.zyd.game.windowbench.fleet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link WorkspacePasswordCipher} 的验收：<b>变换格式</b>（DES/ECB/PKCS5Padding + 十六进制）。
 *
 * <h2>期望值是怎么来的（这条决定了用例有没有意义）</h2>
 * 下面三条密文是 2026-10-27 用<b>独立实现</b>（{@code javax.crypto} 的 DES 加密方向，
 * 密钥 {@value #TEST_KEY}）现场算出来的，不是本类自己加密再自己解密的往返自证。
 * 往返自证在这里<b>证明不了任何事</b>：密钥抄错、模式写成 CBC、填充写错，
 * 只要加解密两端是同一个人写的，往返一样会通过。
 *
 * <p>
 * <b>2026-10-27 起密钥不在源码里</b>（见 {@link WorkspacePasswordCipher} 的类注释）：
 * 它由 {@code -Dwindowbench.workspace.cipherKey} 提供。因此本用例自己设一个<b>测试专用密钥</b>，
 * 锁住的是"同样的明文 + 同样的密钥 + 同样的变换 ⇒ 同样的密文"这条链路；
 * 真实环境能否解开既有配置，取决于使用者传的密钥是否正确 —— 那是部署问题，
 * 不是本类能替人保证的事。
 */
public class WorkspacePasswordCipherTest {

    /** 测试专用密钥（不是任何真实环境的密钥）。DES 只取前 8 字节。 */
    private static final String TEST_KEY = "test-key";

    @Before
    public void installTestKey() {
        System.setProperty(WorkspacePasswordCipher.PROP_CIPHER_KEY, TEST_KEY);
    }

    @After
    public void clearTestKey() {
        System.clearProperty(WorkspacePasswordCipher.PROP_CIPHER_KEY);
    }

    @Test
    public void shouldDecryptWhatAnIndependentImplementationEncrypted() {
        assertEquals("testpass", WorkspacePasswordCipher.decrypt("10BCCC813470692737F5AC03F0688718"));
        assertEquals("1234567890", WorkspacePasswordCipher.decrypt("5CC3AE7C2F4EA70C70B663EEC76DF5FF"));
        assertEquals("a", WorkspacePasswordCipher.decrypt("84BD85EA400567CB"));
    }

    /**
     * 没给密钥时必须<b>明确报错</b>并指出属性名 —— 静默当成"没配口令"会让排查跑到数据库那边去。
     */
    @Test
    public void missingKeyShouldFailWithALocatableMessage() {
        System.clearProperty(WorkspacePasswordCipher.PROP_CIPHER_KEY);
        try {
            WorkspacePasswordCipher.decrypt("10BCCC813470692737F5AC03F0688718");
            fail("没有密钥时必须抛异常，而不是返回乱码或 null");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指出属性名: " + expected.getMessage(),
                    expected.getMessage().contains(WorkspacePasswordCipher.PROP_CIPHER_KEY));
        }
    }

    /**
     * 小写密文也要能解：配置文件里的密文由服务端生成（大写），但手工改过的人
     * 可能写成小写，而十六进制本身大小写不敏感 —— 这里失败的话，症状会是
     * "明明口令没错却解不开"，很难联想到大小写。
     */
    @Test
    public void hexShouldBeCaseInsensitive() {
        assertEquals("testpass", WorkspacePasswordCipher.decrypt("10bccc813470692737f5ac03f0688718"));
    }

    @Test
    public void oddLengthCipherTextShouldBeRejectedWithALocatableMessage() {
        try {
            WorkspacePasswordCipher.decrypt("10BCCC813470692737F5AC03F068871");
            fail("奇数长度的密文必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要说清是长度问题: " + expected.getMessage(),
                    expected.getMessage().contains("偶数"));
        }
    }

    @Test
    public void nonHexCharacterShouldBeRejectedRatherThanSilentlyCorruptThePassword() {
        try {
            WorkspacePasswordCipher.decrypt("10BCCC813470692737F5AC03F068871Z");
            fail("含非十六进制字符的密文必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要指出那个字符: " + expected.getMessage(),
                    expected.getMessage().contains("非十六进制"));
        }
    }

    /**
     * 密文长度合法但内容不对（例如把明文口令填进了密文字段）时必须<b>抛异常</b>，
     * 而不是返回一段乱码 —— 后者会被当成口令传给数据库，报出的是
     * "Access denied"，排查方向完全跑偏。
     */
    @Test
    public void wrongCipherTextShouldFailLoudlyInsteadOfReturningGarbage() {
        try {
            // "testpass" 的明文十六进制（长度合法、但不是密文）。
            WorkspacePasswordCipher.decrypt("7465737470617373");
            fail("不是有效密文时必须抛异常");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指向配置文件里的口令字段: " + expected.getMessage(),
                    expected.getMessage().contains("Resource_Password"));
        }
    }
}
