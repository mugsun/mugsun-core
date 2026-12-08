package com.mugsun.core.tx.outbox;

/**
 * 本地消息表（Transactional Outbox）投递状态。
 */
public enum OutboxStatus {
	/** 待投递 */
	PENDING,
	/** 已被某个中继节点认领正在投递 */
	PROCESSING,
	/** 已成功投递到消息通道 */
	SENT,
	/** 重试次数耗尽，进入人工介入死信态 */
	DEAD
}
