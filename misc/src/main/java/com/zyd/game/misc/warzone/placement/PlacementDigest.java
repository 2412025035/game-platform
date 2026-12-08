package com.zyd.game.misc.warzone.placement;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 承载方案的<b>内容摘要</b>：同一份方案在任何进程算出同一个串。
 *
 * <p><b>规范文本</b>：{@code purpose|snapshotVersion|policyVersion|groupIndex:ownerNodeId:ownerEpoch,...}，
 * 成员按 {@code (groupIndex, ownerNodeId)} 升序拼接。
 *
 * <p><b>为什么必须排序</b>：不排序就等于把遍历顺序编进摘要，而遍历顺序取决于构造顺序 ——
 * 于是两个进程对同一份方案算出不同摘要，却都「正确」。
 *
 * <p><b>为什么包含 {@code ownerEpoch} 却<b>不</b>包含 {@code host} / {@code port} / {@code generation}</b>：
 * <ul>
 *   <li>代次是分片归属的一部分：同一个节点在租约丢失后重新取得该组时，映射没变但代次变了，
 *       这<b>是</b>一次真实变化（旧主的迟到写必须被拒），所以它必须让摘要变；</li>
 *   <li>地址与进程代次是部署信息：算进摘要会让「换机器 / 重启」看起来像「换了分片方案」，
 *       从而触发不必要的全量重载。</li>
 * </ul>
 *
 * <p><b>为什么不含 {@code placementVersion}</b>：摘要描述「内容」，版本描述「第几次发布」。
 * 编进去会让「内容相同的重复发布」变成不同摘要，幂等判定随之失效。
 *
 * <p><b>并发</b>：无状态（{@link MessageDigest} 每次新建）。
 */
final class PlacementDigest {

    private PlacementDigest() {
    }

    /** 按方案内容计算摘要。 */
    static String of(String purpose, long snapshotVersion, long policyVersion, List<GroupPlacement> placements) {
        List<GroupPlacement> sorted = new ArrayList<>(placements);
        sorted.sort(PlacementDigest::compare);
        StringBuilder text = new StringBuilder(128);
        text.append(purpose).append('|').append(snapshotVersion).append('|').append(policyVersion).append('|');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                text.append(',');
            }
            GroupPlacement placement = sorted.get(i);
            text.append(placement.groupIndex()).append(':').append(placement.ownerNodeId())
                    .append(':').append(placement.ownerEpoch());
        }
        return sha256Hex(text.toString());
    }

    private static int compare(GroupPlacement a, GroupPlacement b) {
        int byGroup = Integer.compare(a.groupIndex(), b.groupIndex());
        return byGroup != 0 ? byGroup : a.ownerNodeId().compareTo(b.ownerNodeId());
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
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }
}
