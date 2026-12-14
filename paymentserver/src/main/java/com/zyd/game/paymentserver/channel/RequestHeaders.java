package com.zyd.game.paymentserver.channel;

import java.util.Locale;
import java.util.Map;

/** {@link PayChannelVerifier.Headers} 的只读实现：大小写不敏感（HTTP 头本身不区分大小写）。 */
public final class RequestHeaders implements PayChannelVerifier.Headers {

    private final Map<String, String> lowerCase;

    public RequestHeaders(Map<String, String> headers) {
        java.util.HashMap<String, String> copy = new java.util.HashMap<>();
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (name != null && value != null) {
                    copy.put(name.toLowerCase(Locale.ROOT), value);
                }
            });
        }
        this.lowerCase = Map.copyOf(copy);
    }

    @Override
    public String get(String name) {
        return name == null ? null : lowerCase.get(name.toLowerCase(Locale.ROOT));
    }
}
