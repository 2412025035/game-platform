package com.zyd.game.gameserver.user.item;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemType;

/** 只覆盖一次命令涉及定义的稳定摘要；不是全量配置版本。 */
final class ItemDefinitionDigest {

    private ItemDefinitionDigest() {
    }

    static String of(ItemCatalog catalog, List<Item> items) {
        Set<Key> roots = new LinkedHashSet<>();
        for (Item item : items) {
            roots.add(new Key(item.type(), item.defineId()));
        }
        Set<Key> visited = new LinkedHashSet<>();
        List<String> lines = new ArrayList<>();
        for (Key root : roots) {
            appendWithTargets(catalog, root, visited, lines);
        }
        lines.sort(String::compareTo);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(String.join("\n", lines)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    private static void appendWithTargets(ItemCatalog catalog, Key key, Set<Key> visited,
                                          List<String> lines) {
        if (!visited.add(key)) {
            return;
        }
        Optional<ItemDefine> found = catalog.define(key.type(), key.id());
        if (found.isEmpty()) {
            lines.add(key + "|MISSING");
            return;
        }
        ItemDefine define = found.get();
        ItemOverflowRule rule = define.overflow();
        String target = rule.target() == null ? ""
                : rule.target().type().storageName() + "." + rule.target().defineId();
        lines.add(key + "|max=" + define.maxAmount() + "|using=" + define.using()
                + "|storage=" + define.storage() + "|policy=" + rule.policy().configName()
                + "|target=" + target + "|ratio=" + rule.ratio());
        if (rule.target() != null) {
            appendWithTargets(catalog, new Key(rule.target().type(), rule.target().defineId()),
                    visited, lines);
        }
    }

    private record Key(ItemType type, int id) {
        @Override
        public String toString() {
            return type.storageName() + "." + id;
        }
    }
}
