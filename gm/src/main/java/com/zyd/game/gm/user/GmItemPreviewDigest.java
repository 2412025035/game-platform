package com.zyd.game.gm.user;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * <b>预览摘要</b>：把「规范化意图 + 路径 + 所有者上下文 + 预览结果 + 过期时刻」绑成 64 位摘要。
 *
 * <p>确认时必须原样回传并与命令行里的值比对 —— 这样「预览时看到的」与「确认后要执行的」
 * 只能是同一份内容：换了物品、换了投递路径、定义版本变了或有效期改了，摘要都对不上。
 * 它不是通用乐观锁，也不用于判重（判重仍是游戏服的 {@code user_item_command}）。
 *
 * <p>字符串字段用「长度:内容|」编码，避免消息/拒收原因里的分隔符造成拼接歧义。
 */
final class GmItemPreviewDigest {

    private GmItemPreviewDigest() {
    }

    static String of(String payloadDigest, String previewContext, long previewExpiresAtMs,
                     UserItemPreviewView view) {
        StringBuilder text = new StringBuilder(256);
        appendField(text, payloadDigest);
        appendField(text, previewContext);
        text.append(previewExpiresAtMs).append('|');
        appendField(text, view.outcome());
        appendField(text, view.resultCode());
        appendField(text, view.message());
        text.append(view.online()).append('|');
        appendField(text, view.deliveryPath());
        appendField(text, view.mailNotice());
        text.append(view.rows().size()).append('|');
        for (UserItemPreviewView.Row row : view.rows()) {
            appendField(text, row.type());
            text.append(row.defineId()).append('|');
            text.append(row.requested()).append('|');
            text.append(row.currentAmount()).append('|');
            text.append(row.granted()).append('|');
            text.append(row.overflow()).append('|');
            appendField(text, row.policy());
            text.append(row.mailed()).append('|');
            appendField(text, row.convertedType());
            text.append(row.convertedDefineId()).append('|');
            text.append(row.convertedAmount()).append('|');
            text.append(row.convertedRemainder()).append('|');
            text.append(row.rejected()).append('|');
            appendField(text, row.rejectReason());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行时缺少 SHA-256（java.security.MessageDigest）", e);
        }
    }

    private static void appendField(StringBuilder text, String value) {
        String safe = value == null ? "" : value;
        text.append(safe.length()).append(':').append(safe).append('|');
    }
}
