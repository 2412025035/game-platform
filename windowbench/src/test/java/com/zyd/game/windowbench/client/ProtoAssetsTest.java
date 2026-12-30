package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

/**
 * 协议产物定位规则：当前仓库 {@code proto/} 是唯一权威来源，不搜索外部工程目录。
 * <p>
 * 用真实仓库根 + 合成的「外部工程产物目录」做双向验证：
 * 外部产物在仓库外时绝不能被误认；显式 {@code -D} 覆盖与发行包布局仍按约定生效。
 */
public class ProtoAssetsTest {

    @Test
    public void repoProtoIsTheSingleSourceOfTruth() {
        Path repoProto = ProtoAssets.findRepoProto();
        assertTrue("当前仓库 proto/ 下必须有真实协议产物", repoProto != null);
        assertEquals("描述符与映射都指向当前仓库的 proto/",
                repoProto.normalize(), ProtoAssets.descriptorSetDir());
        assertEquals(repoProto.normalize(), ProtoAssets.mappingXml());
        assertTrue(ProtoAssets.isDescriptorSetAvailable());
    }

    @Test
    public void explicitOverridesTakePrecedence() throws IOException {
        Path temp = Files.createTempDirectory("proto-assets-override");
        Path desc = Files.createDirectories(temp.resolve("ds"));
        Path mapping = Files.createFile(temp.resolve("mapping.xml"));
        String oldDesc = System.getProperty(ProtoAssets.PROP_DESC_SET);
        String oldMapping = System.getProperty(ProtoAssets.PROP_MAPPING);
        try {
            System.setProperty(ProtoAssets.PROP_DESC_SET, desc.toString());
            System.setProperty(ProtoAssets.PROP_MAPPING, mapping.toString());
            assertEquals(desc.normalize(), ProtoAssets.descriptorSetDir());
            assertEquals(mapping.normalize(), ProtoAssets.mappingXml());
        } finally {
            restore(ProtoAssets.PROP_DESC_SET, oldDesc);
            restore(ProtoAssets.PROP_MAPPING, oldMapping);
            deleteRecursively(temp);
        }
    }

    @Test
    public void externalGeneratedSourcesAreNeverUsed() throws IOException {
        // 在仓库根的兄弟目录放一份"完整外部产物"，模拟旧版 ../../server/pjc5-mainserver 布局。
        // 当前实现只向上找本仓库的 proto/，不向下钻其它工程，因此绝不应命中它。
        Path repoProto = ProtoAssets.findRepoProto();
        assertTrue(repoProto != null);
        Path repoRoot = repoProto.getParent();
        Path fakeExternal = Files.createDirectories(repoRoot.resolve("../fake-external-module")
                .resolve("target/generated-sources/proto_desc_set"));
        Path fakeMapping = Files.createDirectories(fakeExternal.getParent()
                .resolve("proto_mapping"));
        Files.createFile(fakeExternal.resolve("external.ds"));
        Files.createFile(fakeMapping.resolve("proto_mapping.xml"));
        try {
            assertEquals("外部 target/generated-sources 产物必须被忽略",
                    repoProto.normalize(), ProtoAssets.descriptorSetDir());
        } finally {
            deleteRecursively(fakeExternal.getParent().getParent().getParent());
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(p);
            }
        }
    }
}
