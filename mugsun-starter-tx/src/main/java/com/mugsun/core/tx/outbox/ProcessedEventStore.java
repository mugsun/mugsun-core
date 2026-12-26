package com.mugsun.core.tx.outbox;

import java.time.Instant;

/**
 * 消费端幂等去重存储 SPI：配合 Outbox 的至少一次投递语义实现有效一次（effectively-once）消费。
 */
public interface ProcessedEventStore {

	/**
	 * 尝试登记已处理事件；返回 {@code true} 表示首次见到（允许执行），{@code false} 表示重复事件应直接跳过。
	 */
	boolean tryMarkProcessed(String consumerGroup, String eventId, Instant processedAt);
}
