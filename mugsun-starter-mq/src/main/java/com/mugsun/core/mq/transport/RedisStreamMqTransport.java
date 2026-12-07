package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 基于 Redis Stream 的轻量分布式消息传输：无需额外部署独立 MQ 集群即可实现跨服务消息持久化写入。
 * 消费端可配合应用自建的消费组轮询或业务自定义 {@link MqTransport} 扩展。
 */
public class RedisStreamMqTransport implements MqTransport {

	private static final Logger log = LoggerFactory.getLogger(RedisStreamMqTransport.class);

	private final StringRedisTemplate redis;
	private final long maxLen;
	private final LocalMqTransport localFallback = new LocalMqTransport();

	public RedisStreamMqTransport(StringRedisTemplate redis, long maxLen) {
		this.redis = redis;
		this.maxLen = maxLen;
	}

	@Override
	public String send(MqMessage message) {
		Map<String, String> fields = new LinkedHashMap<>();
		fields.put("id", message.id());
		fields.put("topic", message.topic());
		fields.put("tag", message.tag());
		fields.put("key", message.key());
		fields.put("payload", message.payload());
		fields.put("timestamp", String.valueOf(message.timestamp()));
		message.headers().forEach((k, v) -> fields.put("h:" + k, v));

		RecordId recordId = redis.opsForStream().add(StreamRecords.string(fields).withStreamKey(message.topic()));
		if (maxLen > 0) {
			redis.opsForStream().trim(message.topic(), maxLen, true);
		}
		localFallback.send(message);
		return recordId != null ? recordId.getValue() : message.id();
	}

	@Override
	public void subscribe(String topic, MqConsumer consumer) {
		log.info("RedisStreamMqTransport 已登记主题 {} 的本地监听器（跨实例消费请配合 Redis Stream 消费组）", topic);
		localFallback.subscribe(topic, consumer);
	}
}
