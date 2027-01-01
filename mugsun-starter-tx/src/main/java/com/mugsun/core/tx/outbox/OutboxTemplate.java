package com.mugsun.core.tx.outbox;

import com.mugsun.core.tool.context.TenantContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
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
		return enqueue(topic, tag, aggregateType, aggregateId, payload, headers, null);
	}

	/** 在当前业务事务中入队。指定首次投递的绝对时间，传入 {@code null} 表示提交后立即可投递。 */
	public OutboxEvent enqueue(String topic, String tag, String aggregateType, String aggregateId,
							   String payload, Map<String, String> headers, Instant deliverAt) {
		OutboxEvent event = OutboxTransaction.write(store instanceof JdbcOutboxStore jdbc ? jdbc.dataSource() : null,
			"Outbox 入队必须在业务数据库事务内调用，数据源须绑定到尚未完成的事务",
			() -> insert(topic, tag, aggregateType, aggregateId, payload, headers, deliverAt));
		if (relay != null) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					relay.triggerAsync();
				}
			});
		}
		return event;
	}

	/** 主动选择无事务写入，调用方后续失败无法撤回事件。 */
	public OutboxEvent enqueueWithoutTransaction(String topic, String aggregateType, String aggregateId, String payload) {
		return enqueueWithoutTransaction(topic, "", aggregateType, aggregateId, payload, Map.of());
	}

	/** 主动选择无事务写入，落库后立即通知中继器。已有事务时应使用 {@code enqueue}。 */
	public OutboxEvent enqueueWithoutTransaction(String topic, String tag, String aggregateType, String aggregateId,
												String payload, Map<String, String> headers) {
		if (TransactionSynchronizationManager.isActualTransactionActive()
			|| (store instanceof JdbcOutboxStore jdbc && OutboxTransaction.enlisted(jdbc.dataSource()))) {
			throw new IllegalStateException("当前已有事务，请使用 enqueue");
		}
		OutboxEvent event = insert(topic, tag, aggregateType, aggregateId, payload, headers, null);
		if (relay != null) {
			relay.triggerAsync();
		}
		return event;
	}

	private OutboxEvent insert(String topic, String tag, String aggregateType, String aggregateId,
							   String payload, Map<String, String> headers, Instant deliverAt) {
		String tenantId = TenantContextHolder.currentTenantId().orElse("");
		OutboxEvent event = OutboxEvent.pending(topic, tag, aggregateType, aggregateId, tenantId, payload, headers, deliverAt);
		store.insert(event);
		return event;
	}
}
