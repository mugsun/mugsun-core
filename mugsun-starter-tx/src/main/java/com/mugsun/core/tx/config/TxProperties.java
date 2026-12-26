package com.mugsun.core.tx.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 分布式事务配置（前缀 {@code mugsun.tx}），默认关闭。
 */
@ConfigurationProperties(prefix = "mugsun.tx")
public class TxProperties {

	public enum Mode {
		/** 检测到 Seata 自动接入，否则退回本地协调器 */
		AUTO,
		/** 仅本地协调器 */
		LOCAL,
		/** 强制 Seata，未引入 Seata 客户端时拒绝启动 */
		SEATA
	}

	/** 总开关，默认关闭 */
	private boolean enabled = false;

	/** 协调模式 */
	private Mode mode = Mode.AUTO;

	/** 默认超时秒数 */
	private int defaultTimeoutSeconds = 60;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public Mode getMode() {
		return mode;
	}

	public void setMode(Mode mode) {
		this.mode = mode == null ? Mode.AUTO : mode;
	}

	public int getDefaultTimeoutSeconds() {
		return defaultTimeoutSeconds;
	}

	public void setDefaultTimeoutSeconds(int defaultTimeoutSeconds) {
		this.defaultTimeoutSeconds = defaultTimeoutSeconds <= 0 ? 60 : defaultTimeoutSeconds;
	}
}
