package com.mugsun.core.mq.message;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 统一消息体：屏蔽底层消息中间件差异，携带主题、标签、业务键、负载与扩展头（如租户、追踪号）。
 */
public record MqMessage(
	String id,
	String topic,
	String tag,
	String key,
	String payload,
	Map<String, String> headers,
	long timestamp
) {

	public MqMessage {
		Objects.requireNonNull(topic, "topic must not be null");
		if (topic.isBlank()) {
			throw new IllegalArgumentException("topic must not be blank");
		}
		id = (id == null || id.isBlank()) ? UUID.randomUUID().toString().replace("-", "") : id;
		tag = tag == null ? "" : tag;
		key = key == null ? "" : key;
		payload = payload == null ? "" : payload;
		headers = headers == null || headers.isEmpty()
			? Map.of()
			: Collections.unmodifiableMap(new LinkedHashMap<>(headers));
		timestamp = timestamp <= 0 ? Instant.now().toEpochMilli() : timestamp;
	}

	public static MqMessage of(String topic, String payload) {
		return new MqMessage(null, topic, "", "", payload, Map.of(), 0L);
	}

	public MqMessage withTag(String newTag) {
		return new MqMessage(id, topic, newTag, key, payload, headers, timestamp);
	}

	public MqMessage withKey(String newKey) {
		return new MqMessage(id, topic, tag, newKey, payload, headers, timestamp);
	}

	public MqMessage withHeader(String name, String value) {
		Map<String, String> copy = new LinkedHashMap<>(headers);
		if (value == null) {
			copy.remove(name);
		} else {
			copy.put(name, value);
		}
		return new MqMessage(id, topic, tag, key, payload, copy, timestamp);
	}
}
