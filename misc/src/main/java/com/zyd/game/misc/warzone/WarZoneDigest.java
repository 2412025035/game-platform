package com.zyd.game.misc.warzone;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 内容摘要：<b>同一份划分在任何进程算出同一个串</b>，且<b>预览与已发布结果用同一个口径</b>。
 *
 * <p><b>算法与输入</b>：SHA-256，输入是规范化文本
 * {@code purpose|periodKey|directoryVersion|ruleVersion|groupIndex:zoneId,...}，
 * 其中成员<b>按 (groupIndex, zoneId) 升序</b>拼接。
 *
 * <p><b>为什么必须排序</b>：不排序就等于把「遍历顺序」编进摘要，而遍历顺序取决于
 * HashMap 的桶序或构造顺序 —— 于是两个进程算出两个摘要，却都是「对的」。
 *
 * <p><b>为什么预览与快照共用同一个函数</b>：曾经这里是两个函数，快照那版把
 * {@code periodKey} 的位置换成了 {@code snapshotVersion}，结果「同一份划分」在预览与发布后
 * 得到两个摘要 —— GM 的差异预览会永远显示「内容全变了」，而且没有任何链路会报错。
 * 现在只有一处 {@link #canonical}，两条入口都走它。
 *
 * <p><b>为什么不含 snapshotVersion / 生效时间</b>：摘要描述的是「划分内容」，不是「什么时候生效」。
 * 编进去会让「同一份划分换了生效时间」变成新内容，从而无法回答「两次发布的内容是否相同」。
 *
 * <p><b>为什么用 SHA-256 而不是 base-util 的 MD5</b>：摘要会出现在对外展示与排查里，
 * MD5 会让人误以为它是「安全校验」。这里只需要「内容变一个字符就变」，SHA-256 语义更准确，
 * 且 JDK 自带、不引入依赖。
 *
 * <p><b>并发</b>：无状态（{@link MessageDigest} 每次新建）。
 */
final class WarZoneDigest {

    private WarZoneDigest() {
    }

    /** 计算<b>预览</b>结果的摘要。 */
    static String of(String purpose, String periodKey, long directoryVersion, long ruleVersion,
                     List<ZoneAssignment> groups) {
        List<ZoneAssignment> sorted = new ArrayList<>(groups);
        sorted.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        List<int[]> pairs = new ArrayList<>();
        for (ZoneAssignment group : sorted) {
            for (int zoneId : group.zoneIds()) {
                pairs.add(new int[] {group.groupIndex(), zoneId});
            }
        }
        return canonical(purpose, periodKey, directoryVersion, ruleVersion, pairs);
    }

    /**
     * 计算<b>已发布</b>快照的摘要（重算用）。
     *
     * <p>与 {@link #of} 同一个规范文本，因此「同内容的预览」与「同内容的快照」摘要相同 ——
     * 这条由 {@code WarZoneSnapshot.digestMatches()} 与用例双向钉住。
     */
    static String ofWarZones(String purpose, String periodKey, long directoryVersion, long ruleVersion,
                             List<WarZone> warZones) {
        List<WarZone> sorted = new ArrayList<>(warZones);
        sorted.sort((a, b) -> Integer.compare(a.ref().groupIndex(), b.ref().groupIndex()));
        List<int[]> pairs = new ArrayList<>();
        for (WarZone warZone : sorted) {
            for (int zoneId : warZone.zoneIds()) {
                pairs.add(new int[] {warZone.ref().groupIndex(), zoneId});
            }
        }
        return canonical(purpose, periodKey, directoryVersion, ruleVersion, pairs);
    }

    private static String canonical(String purpose, String periodKey, long directoryVersion, long ruleVersion,
                                    List<int[]> pairs) {
        List<int[]> sorted = new ArrayList<>(pairs);
        sorted.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        StringBuilder text = new StringBuilder(256);
        text.append(purpose).append('|').append(periodKey).append('|')
                .append(directoryVersion).append('|').append(ruleVersion).append('|');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                text.append(',');
            }
            text.append(sorted.get(i)[0]).append(':').append(sorted.get(i)[1]);
        }
        return sha256Hex(text.toString());
    }
    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须提供的算法；走到这里说明运行环境被裁剪过，必须响亮失败。
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }
}