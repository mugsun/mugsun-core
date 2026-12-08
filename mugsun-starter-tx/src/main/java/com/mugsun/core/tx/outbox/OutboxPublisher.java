package com.mugsun.core.tx.outbox;

/**
 * Outbox 事件发布器：负责把中继器捞出的事件投递到下游通道（默认桥接 {@code MqTemplate}，也可自定义）。
 */
@FunctionalInterface
public interface OutboxPublisher {

	void publish(OutboxEvent event);
}
