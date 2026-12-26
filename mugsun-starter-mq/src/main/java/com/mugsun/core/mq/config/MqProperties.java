package com.mugsun.core.mq.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 消息队列配置（前缀 {@code mugsun.mq}），默认关闭，避免给不需要消息队列的应用增加开销。
 */
@ConfigurationProperties(prefix = "mugsun.mq")
public class MqProperties {

	public enum Type {
		/** 有可用 Redis 时走 Redis Stream 消费组 + Pub/Sub 广播，没有时退回本地分发 */
		AUTO,
		/** 仅进程内分发 */
		LOCAL,
		/** 强制 Redis，找不到 Redis 连接时拒绝启动 */
		REDIS
	}

	/** 总开关，默认关闭 */
	private boolean enabled = false;

	/** 传输实现类型 */
	private Type type = Type.AUTO;

	/** 主题统一前缀（例如 {@code mugsun:mq:}） */
	private String topicPrefix = "mugsun:mq:";

	/** 集群广播频道前缀（例如 {@code mugsun:broadcast:}） */
	private String broadcastPrefix = "mugsun:broadcast:";

	/** Redis Stream 最大保留条数（近似裁剪），{@code <= 0} 表示不裁剪 */
	private long streamMaxLen = 10000L;

	/** 默认消费组名称 */
	private String consumerGroup = "mugsun-default";

	/** 消费者节点名称（留空时自动生成唯一节点标识） */
	private String consumerName = "";

	/** 单次 XREADGROUP 批量拉取条数 */
	private int pollBatchSize = 16;

	/** XREADGROUP 阻塞等待毫秒数 */
	private long pollBlockMs = 1000L;

	/** 单条消息消费失败后的最大重试次数（不含首次执行，0 表示不重试直接入死信） */
	private int maxRetries = 3;

	/** 重试基础间隔毫秒数（按重试次数线性退避） */
	private long retryDelayMs = 200L;

	/** 待确认消息（Pending）超过该空闲毫秒数后，由同组健康消费者通过 XCLAIM 接管 */
	private long claimIdleMs = 60_000L;

	/** 故障认领（XPENDING/XCLAIM）扫描间隔毫秒数，{@code <= 0} 表示禁用后台认领 */
	private long claimIntervalMs = 10_000L;

	/** 死信流后缀（死信流键名 = 原主题键名 + dlqSuffix） */
	private String dlqSuffix = ":dlq";

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public Type getType() {
		return type;
	}

	public void setType(Type type) {
		this.type = type == null ? Type.AUTO : type;
	}

	public String getTopicPrefix() {
		return topicPrefix;
	}

	public void setTopicPrefix(String topicPrefix) {
		this.topicPrefix = topicPrefix == null ? "" : topicPrefix;
	}

	public String getBroadcastPrefix() {
		return broadcastPrefix;
	}

	public void setBroadcastPrefix(String broadcastPrefix) {
		this.broadcastPrefix = broadcastPrefix == null ? "" : broadcastPrefix;
	}

	public long getStreamMaxLen() {
		return streamMaxLen;
	}

	public void setStreamMaxLen(long streamMaxLen) {
		this.streamMaxLen = streamMaxLen;
	}

	public String getConsumerGroup() {
		return consumerGroup;
	}

	public void setConsumerGroup(String consumerGroup) {
		this.consumerGroup = (consumerGroup == null || consumerGroup.isBlank()) ? "mugsun-default" : consumerGroup.trim();
	}

	public String getConsumerName() {
		return consumerName;
	}

	public void setConsumerName(String consumerName) {
		this.consumerName = consumerName == null ? "" : consumerName.trim();
	}

	public int getPollBatchSize() {
		return pollBatchSize;
	}

	public void setPollBatchSize(int pollBatchSize) {
		this.pollBatchSize = Math.max(1, pollBatchSize);
	}

	public long getPollBlockMs() {
		return pollBlockMs;
	}

	public void setPollBlockMs(long pollBlockMs) {
		this.pollBlockMs = Math.max(50L, pollBlockMs);
	}

	public int getMaxRetries() {
		return maxRetries;
	}

	public void setMaxRetries(int maxRetries) {
		this.maxRetries = Math.max(0, maxRetries);
	}

	public long getRetryDelayMs() {
		return retryDelayMs;
	}

	public void setRetryDelayMs(long retryDelayMs) {
		this.retryDelayMs = Math.max(0L, retryDelayMs);
	}

	public long getClaimIdleMs() {
		return claimIdleMs;
	}

	public void setClaimIdleMs(long claimIdleMs) {
		this.claimIdleMs = Math.max(100L, claimIdleMs);
	}

	public long getClaimIntervalMs() {
		return claimIntervalMs;
	}

	public void setClaimIntervalMs(long claimIntervalMs) {
		this.claimIntervalMs = claimIntervalMs;
	}

	public String getDlqSuffix() {
		return dlqSuffix;
	}

	public void setDlqSuffix(String dlqSuffix) {
		this.dlqSuffix = (dlqSuffix == null || dlqSuffix.isBlank()) ? ":dlq" : dlqSuffix;
	}
}
