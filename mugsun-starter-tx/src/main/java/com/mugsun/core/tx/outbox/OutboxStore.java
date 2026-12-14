package com.mugsun.core.tx.outbox;

import java.time.Instant;
import java.util.List;

/**
 * 本地消息表存储扩展点：默认提供标准 JDBC 实现（兼容 PostgreSQL / MySQL / 达梦 / 金仓 / H2）。
 */
public interface OutboxStore {

	/** 写入一条待投递事件（在调用方当前数据库事务内执行） */
	void insert(OutboxEvent event);

	/**
	 * 原子认领一批到期未投递事件并置为 {@link OutboxStatus#PROCESSING}，避免多实例并发重复投递。
	 */
	List<OutboxEvent> claimBatch(String workerId, int limit, Instant now);

	/**
	 * 标记事件已成功投递。必须带认领它的 workerId 做 CAS（{@code status=PROCESSING AND locked_by=workerId}）：
	 * 投递超过锁超时被别人重新认领并成功后，本 worker 的失败收尾不许把已发送事件改回待发送。
	 */
	void markSent(String eventId, String workerId, Instant sentAt);

	/** 标记事件投递失败并安排下次退避重试（CAS 条件同 {@link #markSent}） */
	void markRetry(String eventId, String workerId, int nextRetryCount, Instant nextRetryAt, String error);

	/** 标记事件重试耗尽进入死信态（CAS 条件同 {@link #markSent}） */
	void markDead(String eventId, String workerId, int retryCount, String error);

	/** 回收超时的 PROCESSING 孤儿记录（如中继节点崩溃遗留） */
	int resetStaleProcessing(Instant staleBefore, Instant now);
}
