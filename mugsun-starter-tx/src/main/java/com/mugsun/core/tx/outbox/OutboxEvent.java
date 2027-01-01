package com.mugsun.core.tx.outbox;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 本地消息表事件记录：与业务写入落在同一关系库本地事务内，保证「业务落库」与「事件必发」原子一致。
 */
public record OutboxEvent(
	String id,
	String topic,
	String tag,
	String aggregateType,
	String aggregateId,
	String tenantId,
	String payload,
	Map<String, String> headers,
	OutboxStatus status,
	int retryCount,
	Instant nextRetryAt,
	Instant createdAt,
	String lastError
) {

	public OutboxEvent {
		id = (id == null || id.isBlank()) ? UUID.randomUUID().toString().replace("-", "") : id;
		Objects.requireNonNull(topic, "topic must not be null");
		if (topic.isBlank()) {
			throw new IllegalArgumentException("topic must not be blank");
		}
		tag = tag == null ? "" : tag;
		aggregateType = aggregateType == null ? "" : aggregateType;
		aggregateId = aggregateId == null ? "" : aggregateId;
		tenantId = tenantId == null ? "" : tenantId;
		payload = payload == null ? "" : payload;
		headers = headers == null ? Map.of() : Map.copyOf(headers);
		status = status == null ? OutboxStatus.PENDING : status;
		if (retryCount < 0) {
			throw new IllegalArgumentException("retryCount must not be negative");
		}
		Instant now = Instant.now();
		createdAt = createdAt == null ? now : createdAt;
		nextRetryAt = nextRetryAt == null ? createdAt : nextRetryAt;
		lastError = lastError == null ? "" : lastError;
	}

	public static OutboxEvent pending(String topic, String tag, String aggregateType, String aggregateId,
									  String tenantId, String payload, Map<String, String> headers) {
		return pending(topic, tag, aggregateType, aggregateId, tenantId, payload, headers, null);
	}

	/** 指定首次投递的绝对时间，传入 {@code null} 表示立即投递。 */
	public static OutboxEvent pending(String topic, String tag, String aggregateType, String aggregateId,
									  String tenantId, String payload, Map<String, String> headers, Instant deliverAt) {
		return new OutboxEvent(null, topic, tag, aggregateType, aggregateId, tenantId, payload, headers,
			OutboxStatus.PENDING, 0, deliverAt, null, "");
	}

	// 沿用原有记录格式，首次到期时间与创建时间相同表示立即投递。
	boolean immediate() {
		return nextRetryAt.equals(createdAt);
	}
}
