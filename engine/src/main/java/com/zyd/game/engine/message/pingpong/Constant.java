package com.zyd.game.engine.message.pingpong;

import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;

class Constant {
    static final String JSON_KEY_CLIENT_TIMESTAMP = "clientTimestamp";
    static final String JSON_KEY_SERVER_TIMESTAMP = "serverTimestamp";
    static final int MIN_JSON_BYTES_SIZE = ("{\"" + Constant.JSON_KEY_CLIENT_TIMESTAMP + "\":0}").getBytes(StandardCharsets.UTF_8).length;
    static final byte[] EMPTY_JSON_STRING_BYTES = "{}".getBytes(StandardCharsets.UTF_8);

    public static byte[] constructJsonBytes(double clientTimestamp, double serverTimestamp) {
        JsonObject jsonObject = new JsonObject();
        jsonObject.addProperty(Constant.JSON_KEY_CLIENT_TIMESTAMP, clientTimestamp);
        jsonObject.addProperty(Constant.JSON_KEY_SERVER_TIMESTAMP, serverTimestamp);
        return jsonObject.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] constructJsonBytes(double clientTimestamp) {
        JsonObject jsonObject = new JsonObject();
        jsonObject.addProperty(Constant.JSON_KEY_CLIENT_TIMESTAMP, clientTimestamp);
        return jsonObject.toString().getBytes(StandardCharsets.UTF_8);
    }
}
