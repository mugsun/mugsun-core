package com.mugsun.core.tx.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 本地消息表（Transactional Outbox）配置（前缀 {@code mugsun.tx.outbox}），默认关闭。
 */
@ConfigurationProperties(prefix = "mugsun.tx.outbox")
public class OutboxProperties {

	static final int MAX_BATCH_SIZE = 1000;
	static final int DEFAULT_MAX_LEASE_RECOVERIES = 5;

	/** 是否启用本地消息表与中继器，默认关闭 */
	private boolean enabled = false;

	/** 是否启动后台中继器轮询，默认开启；仅消费域无本地消息表时可关闭 */
	private boolean relayEnabled = true;

	/** 本地消息表名 */
	private String tableName = "sys_tx_outbox";

	/** 消费端幂等去重表名 */
	private String processedTableName = "sys_tx_processed_event";

	/** 单轮最多处理的事件数，每次发布前单独认领一条。 */
	private int batchSize = 32;

	/** 最大投递重试次数（不含首次） */
	private int maxRetries = 5;

	/** 进程崩溃后同一事件允许的租约回收次数，达到上限即转死信。 */
	private int maxLeaseRecoveries = DEFAULT_MAX_LEASE_RECOVERIES;

	/** 退避重试基数毫秒数 */
	private long baseBackoffMs = 1000L;

	/** 后台轮询间隔毫秒数 */
	private long pollIntervalMs = 2000L;

	/** PROCESSING 僵尸锁超时回收毫秒数 */
	private long lockTimeoutMs = 60_000L;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isRelayEnabled() {
		return relayEnabled;
	}

	public void setRelayEnabled(boolean relayEnabled) {
		this.relayEnabled = relayEnabled;
	}

	public String getTableName() {
		return tableName;
	}

	public void setTableName(String tableName) {
		this.tableName = tableName;
	}

	public String getProcessedTableName() {
		return processedTableName;
	}

	public void setProcessedTableName(String processedTableName) {
		this.processedTableName = processedTableName;
	}

	public int getBatchSize() {
		return batchSize;
	}

	public void setBatchSize(int batchSize) {
		this.batchSize = Math.clamp(batchSize, 1, MAX_BATCH_SIZE);
	}

	public int getMaxLeaseRecoveries() {
		return maxLeaseRecoveries;
	}

	public void setMaxLeaseRecoveries(int maxLeaseRecoveries) {
		this.maxLeaseRecoveries = Math.max(1, maxLeaseRecoveries);
	}

	public int getMaxRetries() {
		return maxRetries;
	}

	public void setMaxRetries(int maxRetries) {
		this.maxRetries = Math.max(0, maxRetries);
	}

	public long getBaseBackoffMs() {
		return baseBackoffMs;
	}

	public void setBaseBackoffMs(long baseBackoffMs) {
		this.baseBackoffMs = Math.max(50L, baseBackoffMs);
	}

	public long getPollIntervalMs() {
		return pollIntervalMs;
	}

	public void setPollIntervalMs(long pollIntervalMs) {
		this.pollIntervalMs = Math.max(50L, pollIntervalMs);
	}

	public long getLockTimeoutMs() {
		return lockTimeoutMs;
	}

	public void setLockTimeoutMs(long lockTimeoutMs) {
		this.lockTimeoutMs = Math.max(1000L, lockTimeoutMs);
	}
}
