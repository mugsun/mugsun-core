package com.mugsun.core.tx.outbox;

import java.time.Clock;
import java.util.Objects;

/**
 * 消费端幂等守卫：同一 {@code (consumerGroup, eventId)} 仅执行一次回调，重复投递直接跳过。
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

	/** 首次收到事件时执行 {@code action} 并返回 {@code true}；重复事件直接跳过并返回 {@code false} */
	public boolean runOnce(String consumerGroup, String eventId, Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		if (!store.tryMarkProcessed(consumerGroup, eventId, clock.instant())) {
			return false;
		}
		action.run();
		return true;
	}
}
