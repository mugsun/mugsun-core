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

	/** 认领时由中继器传入本批次唯一的令牌。旧存储仍按工作进程认领。 */
	default List<OutboxEvent> claimBatch(String workerId, int limit, Instant now, String claimToken) {
		return claimBatch(workerId, limit, now);
	}

	/**
	 * 标记事件已成功投递。必须带认领它的 workerId 做 CAS（{@code status=PROCESSING AND locked_by=workerId}）：
	 * 投递超过锁超时被别人重新认领并成功后，本 worker 的失败收尾不许把已发送事件改回待发送。
	 */
	void markSent(String eventId, String workerId, Instant sentAt);

	/** 标记事件投递失败并安排下次退避重试（CAS 条件同 {@link #markSent}） */
	void markRetry(String eventId, String workerId, int nextRetryCount, Instant nextRetryAt, String error);

	/** 标记事件重试耗尽进入死信态（CAS 条件同 {@link #markSent}） */
	void markDead(String eventId, String workerId, int retryCount, String error);

	/** 返回是否写入成功。旧实现无法报告更新行数，正常返回即视为成功。 */
	default boolean tryMarkSent(String eventId, String workerId, Instant sentAt) {
		markSent(eventId, workerId, sentAt);
		return true;
	}

	/** 仅确认本批次的投递。 */
	default boolean tryMarkSent(String eventId, String workerId, String claimToken, Instant sentAt) {
		return tryMarkSent(eventId, workerId, sentAt);
	}

	/** 安排重试并返回更新结果。 */
	default boolean tryMarkRetry(String eventId, String workerId, int count, Instant nextRetryAt, String error) {
		markRetry(eventId, workerId, count, nextRetryAt, error);
		return true;
	}

	/** 仅为本批次安排重试。 */
	default boolean tryMarkRetry(String eventId, String workerId, String claimToken, int count,
								 Instant nextRetryAt, String error) {
		return tryMarkRetry(eventId, workerId, count, nextRetryAt, error);
	}

	/** 标记死信并返回更新结果。 */
	default boolean tryMarkDead(String eventId, String workerId, int count, String error) {
		markDead(eventId, workerId, count, error);
		return true;
	}

	/** 仅将本批次的事件转为死信。 */
	default boolean tryMarkDead(String eventId, String workerId, String claimToken, int count, String error) {
		return tryMarkDead(eventId, workerId, count, error);
	}

	/** 归还未尝试投递的认领，保留重试计数。旧存储不支持时由超时回收处理。 */
	default boolean releaseClaim(String eventId, String workerId, String claimToken, Instant now) {
		return false;
	}

	/** 在发布前确认事件仍由指定 worker 持有，旧实现默认视为已持有。 */
	default boolean isClaimedBy(String eventId, String workerId) {
		return true;
	}

	/**
	 * 在发布前确认事件仍由指定 worker 持有且锁尚未过期。
	 * {@code leaseCutoff} 是锁的最早有效时间（{@code locked_at} 必须晚于它）。
	 */
	default boolean isClaimedBy(String eventId, String workerId, Instant leaseCutoff) {
		return isClaimedBy(eventId, workerId);
	}

	/** 同时验证认领令牌与租期。 */
	default boolean isClaimedBy(String eventId, String workerId, String claimToken, Instant leaseCutoff) {
		return isClaimedBy(eventId, workerId, leaseCutoff);
	}

	/** 回收超时的 PROCESSING 孤儿记录（如中继节点崩溃遗留） */
	int resetStaleProcessing(Instant staleBefore, Instant now);

	/**
	 * 使用存储默认的租约回收上限。旧实现可沿用原有重试策略。
	 *
	 * @param staleBefore 锁超时截止时间
	 * @param now         当前时间（作为回退后下次可投递时间）
	 * @param maxRetries  允许的最大重试次数（不含首次）
	 * @return 被回收（重置或转死信）的记录条数
	 */
	default int resetStaleProcessing(Instant staleBefore, Instant now, int maxRetries) {
		return resetStaleProcessing(staleBefore, now);
	}

	/** 到达租约回收上限时转为死信，回收与发布失败分别计数。 */
	default int resetStaleProcessing(Instant staleBefore, Instant now, int maxRetries, int maxLeaseRecoveries) {
		return resetStaleProcessing(staleBefore, now, maxRetries);
	}
}
