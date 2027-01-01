package com.mugsun.core.tx.outbox;

import java.time.Clock;
import java.util.Objects;

/**
 * 消费端幂等守卫：同一 {@code (consumerGroup, eventId)} 仅执行一次回调，重复投递直接跳过。
 * <p>去重登记与业务回调必须在同一数据库事务里：守卫先登记再跑业务，登记那步必须被业务事务包着——
 * 业务抛错回滚时登记一并回滚，下一次投递还能重跑；没有外层事务时登记即提交、业务失败也撤不回占位，
 * 那条消息就此被当「已处理」吞掉。故无事务时直接抛错（响亮失败好过静默丢消息）。
 */
public class IdempotentConsumerGuard {

	private final ProcessedEventStore store;
	private final Clock clock;

	public IdempotentConsumerGuard(ProcessedEventStore store) {
		this(store, Clock.systemUTC());
	}

	public IdempotentConsumerGuard(ProcessedEventStore store, Clock clock) {
		this.store = Objects.requireNonNull(store, "store must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
	}

	/** 首次收到事件时执行 {@code action} 并返回 {@code true}；重复事件直接跳过并返回 {@code false}。必须在业务事务内调用 */
	public boolean runOnce(String consumerGroup, String eventId, Runnable action) {
		validateIdentifiers(consumerGroup, eventId);
		Objects.requireNonNull(action, "action must not be null");
		boolean inserted = OutboxTransaction.write(store instanceof JdbcProcessedEventStore jdbc ? jdbc.dataSource() : null,
			"幂等消费必须在业务数据库事务内调用，去重登记须与业务同事务回滚",
			() -> store.tryMarkProcessed(consumerGroup, eventId, clock.instant()));
		if (!inserted) {
			return false;
		}
		action.run();
		return true;
	}

	static void validateIdentifiers(String consumerGroup, String eventId) {
		if (consumerGroup == null || consumerGroup.isBlank() || consumerGroup.length() > 64) {
			throw new IllegalArgumentException("consumerGroup must not be blank or longer than 64 characters");
		}
		if (eventId == null || eventId.isBlank() || eventId.length() > 64) {
			throw new IllegalArgumentException("eventId must not be blank or longer than 64 characters");
		}
	}
}
