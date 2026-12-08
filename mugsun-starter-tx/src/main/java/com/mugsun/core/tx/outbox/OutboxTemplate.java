package com.mugsun.core.tx.outbox;

import com.mugsun.core.tool.context.TenantContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.Objects;

/**
 * 本地消息表写入模板：在调用方当前数据库事务内写入 {@link OutboxEvent}；
 * 若事务提交成功则立即唤醒 {@link OutboxRelay} 异步投递，若事务回滚则事件随之回滚不会发出幽灵消息。
 */
public class OutboxTemplate {

	private final OutboxStore store;
	private final OutboxRelay relay;

	public OutboxTemplate(OutboxStore store, OutboxRelay relay) {
		this.store = Objects.requireNonNull(store, "store must not be null");
		this.relay = relay;
	}

	public OutboxEvent enqueue(String topic, String aggregateType, String aggregateId, String payload) {
		return enqueue(topic, "", aggregateType, aggregateId, payload, Map.of());
	}

	public OutboxEvent enqueue(String topic, String tag, String aggregateType, String aggregateId,
							   String payload, Map<String, String> headers) {
		String tenantId = TenantContextHolder.currentTenantId().orElse("");
		OutboxEvent event = OutboxEvent.pending(topic, tag, aggregateType, aggregateId, tenantId, payload, headers);
		store.insert(event);
		if (relay != null) {
			if (TransactionSynchronizationManager.isSynchronizationActive()) {
				TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
					@Override
					public void afterCommit() {
						relay.triggerAsync();
					}
				});
			} else {
				relay.triggerAsync();
			}
		}
		return event;
	}
}
