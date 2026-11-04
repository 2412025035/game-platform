package com.zyd.game.engine.message.pingpong;
import com.zyd.game.engine.api.message.pingpong.PingPongRequest;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;

class PingPongRequest_FromJson extends PingPongRequest {
	private double clientTimestamp;

	public void clear() {
		super.setInputBuffer(null);
		this.clientTimestamp = 0d;
	}

	@Override
	public void setInputBuffer(MyByteBuffer inputBuffer) {
		super.setInputBuffer(inputBuffer);
		if (inputBuffer.remaining() >= Constant.MIN_JSON_BYTES_SIZE) {
			JsonParser jsonParser = new JsonParser();
			JsonElement jsonElement = jsonParser.parse(new String(inputBuffer.getByteArray(inputBuffer.remaining()), StandardCharsets.UTF_8));
			if (jsonElement.isJsonObject()) {
				JsonObject jsonObject = jsonElement.getAsJsonObject();
				JsonElement clientTimestamp = jsonObject.get(Constant.JSON_KEY_CLIENT_TIMESTAMP);
				if (clientTimestamp != null) {
					this.clientTimestamp = clientTimestamp.getAsDouble();
				}
			}
		}
	}

	@Override
	public boolean existsClientTimestamp() {
		return this.clientTimestamp > 0d;
	}

	@Override
	public double getClientTimestamp() {
		return this.clientTimestamp;
	}

}
