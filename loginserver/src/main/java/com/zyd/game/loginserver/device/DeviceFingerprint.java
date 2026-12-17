package com.zyd.game.loginserver.device;

/**
 * <b>客户端上报的原始设备特征</b>：只承载值，不做规范化（见 {@link DeviceFingerprintService}）。
 *
 * <h2>为什么分开成两个类型</h2>
 * 原始特征来自请求（可伪造、可带空白、大小写不一），规范化与哈希是要被测试的算法。
 * 把它们分开，用例可以对「同一台设备换一种写法」与「不同设备恰好字段相同」分别断言。
 *
 * <h2>哪些字段参与</h2>
 * 当前能拿到的：{@code facilityId}（已有）、{@code os}、{@code clientVersion}（已有）。
 * {@code userAgent / screen / timezone / language / canvasHash} 需要 proto 扩展字段，
 * 客户端没报就是 {@code null}，<b>不参与</b>哈希（缺的字段不能变成「所有缺字段的客户端同一台设备」）。
 *
 * @param facilityId   设备标识（客户端生成；可能是空串）
 * @param os           操作系统
 * @param clientVersion 客户端版本
 * @param userAgent    UA（可选）
 * @param screen       屏幕分辨率（可选）
 * @param timezone     时区（可选）
 * @param language     语言（可选）
 * @param canvasHash   Canvas/WebGL 指纹哈希（可选）
 */
public record DeviceFingerprint(String facilityId, String os, String clientVersion,
                                String userAgent, String screen, String timezone, String language,
                                String canvasHash) {

    /** 只用已有字段构造（facilityId / os / clientVersion）。 */
    public static DeviceFingerprint of(String facilityId, String os, String clientVersion) {
        return new DeviceFingerprint(facilityId, os, clientVersion, null, null, null, null, null);
    }
}
