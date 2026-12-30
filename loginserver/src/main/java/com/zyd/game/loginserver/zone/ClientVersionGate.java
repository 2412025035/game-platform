package com.zyd.game.loginserver.zone;

/**
 * 登录期客户端门槛比较（M2）：{@code minClientAsset} 按 buildId 字典序、{@code minClientVersion}
 * 按语义化版本比较。
 */
public final class ClientVersionGate {

    private ClientVersionGate() {
    }

    /**
     * 客户端是否同时满足外壳 build 与版本门槛。
     *
     * @param minClientAsset   最低客户端外壳 build（必填：空值视为不满足，fail-closed）
     * @param minClientVersion 最低客户端版本（空串 = 不限制版本）
     * @param clientAssetBuild 客户端外壳 buildId（空值 = 不满足）
     * @param clientVersion    客户端版本（空值/非语义化版本而在有最低版本要求时不满足）
     */
    public static boolean satisfies(String minClientAsset, String minClientVersion,
                                    String clientAssetBuild, String clientVersion) {
        return assetSatisfies(clientAssetBuild, minClientAsset)
                && versionSatisfies(clientVersion, minClientVersion);
    }

    /** buildId 形如 {@code b-shell-2026-12-22-8f3a2c}，含时间戳，按字典序比较新旧。 */
    public static boolean assetSatisfies(String clientAssetBuild, String minClientAsset) {
        if (minClientAsset == null || minClientAsset.isBlank()) {
            return false;
        }
        if (clientAssetBuild == null || clientAssetBuild.isBlank()) {
            return false;
        }
        return clientAssetBuild.trim().compareTo(minClientAsset.trim()) >= 0;
    }

    /** 语义化版本比较（按数字段，缺失段按 0）；最低版本为空串表示不限制。 */
    public static boolean versionSatisfies(String clientVersion, String minClientVersion) {
        if (minClientVersion == null || minClientVersion.isBlank()) {
            return true;
        }
        int[] min = parseVersion(minClientVersion);
        if (min == null) {
            return false;
        }
        int[] client = parseVersion(clientVersion);
        if (client == null) {
            return false;
        }
        int length = Math.max(min.length, client.length);
        for (int i = 0; i < length; i++) {
            int left = i < client.length ? client[i] : 0;
            int right = i < min.length ? min[i] : 0;
            if (left != right) {
                return left > right;
            }
        }
        return true;
    }

    /**
     * 解析语义化版本：{@code major[.minor[.patch]]}；允许前导 {@code v/V} 与 {@code -suffix} 后缀
     * （后缀不参与比较）。非数字段返回 {@code null}。
     */
    static int[] parseVersion(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.charAt(0) == 'v' || text.charAt(0) == 'V') {
            text = text.substring(1);
        }
        int dash = text.indexOf('-');
        if (dash >= 0) {
            text = text.substring(0, dash);
        }
        if (text.isEmpty()) {
            return null;
        }
        String[] parts = text.split("\\.");
        if (parts.length > 4) {
            return null;
        }
        int[] numbers = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                return null;
            }
            try {
                numbers[i] = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return null;
            }
            if (numbers[i] < 0) {
                return null;
            }
        }
        return numbers;
    }
}
