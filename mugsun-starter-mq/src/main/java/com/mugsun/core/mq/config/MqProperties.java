package com.mugsun.core.mq.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 消息队列配置（前缀 {@code mugsun.mq}），默认关闭，避免给不需要消息队列的应用增加开销。
 */
@ConfigurationProperties(prefix = "mugsun.mq")
public class MqProperties {

	public enum Type {
		/** 有可用 Redis 时走 Redis Stream，没有时退回本地分发 */
		AUTO,
		/** 仅进程内分发 */
		LOCAL,
		/** 强制 Redis Stream，找不到 Redis 连接时拒绝启动 */
		REDIS
	}

	/** 总开关，默认关闭 */
	private boolean enabled = false;

	/** 传输实现类型 */
	private Type type = Type.AUTO;

	/** 主题统一前缀（例如 {@code mugsun:mq:}） */
	private String topicPrefix = "mugsun:mq:";

	/** Redis Stream 最大保留条数（近似裁剪），<=0 表示不裁剪 */
	private long streamMaxLen = 10000L;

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

	public long getStreamMaxLen() {
		return streamMaxLen;
	}

	public void setStreamMaxLen(long streamMaxLen) {
		this.streamMaxLen = streamMaxLen;
	}
}
