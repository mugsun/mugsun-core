package com.mugsun.core.http.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 声明式 HTTP 客户端的配置，前缀 {@code mugsun.http}。
 *
 * <p>超时默认与服务间内部调用一致（连接 2 秒、读取 10 秒）；应用里既有的出站调用若按
 * {@code mugsun.cloud.inner.*} 之外另有口径，用这里的键覆盖即可。
 *
 * <pre>
 * mugsun:
 *   http:
 *     enabled: true
 *     base-url: http://localhost:8080     # 接口注解没写基地址时的兜底
 *     connect-timeout: 2s
 *     read-timeout: 10s
 *     retry:
 *       max-attempts: 3                   # 含首次调用的总次数上限，1 表示不重试
 *       wait-duration: 200ms              # 每次重试前的等待（固定时长）
 *       non-idempotent: false             # 非幂等方法（POST 等）是否也重试，默认不
 *     bulkhead:
 *       max-concurrent-calls: 100         # 同一个客户端同时在飞的调用上限
 *       max-wait-duration: 0s             # 满了以后等多久，0 表示立刻拒绝（抛 BulkheadFullException）
 * </pre>
 */
@ConfigurationProperties(prefix = "mugsun.http")
public class HttpClientProperties implements InitializingBean {

	/** 总开关，默认开启（关掉以后不注册 HttpClientFactory） */
	private boolean enabled = true;

	/** 全局兜底基地址：接口注解的 baseUrl/baseUrlProperty 都没给时用它 */
	private String baseUrl = "";

	/** 连接超时（与内部调用口径一致的 2 秒） */
	private Duration connectTimeout = Duration.ofSeconds(2);

	/** 读取超时（与内部调用口径一致的 10 秒） */
	private Duration readTimeout = Duration.ofSeconds(10);

	/** 重试策略 */
	private Retry retry = new Retry();

	/** 舱壁（bulkhead）策略：限制单个客户端的并发在飞调用数 */
	private Bulkhead bulkhead = new Bulkhead();

	@Override
	public void afterPropertiesSet() {
		requirePositive("connect-timeout", connectTimeout);
		requirePositive("read-timeout", readTimeout);
		if (retry == null) {
			retry = new Retry();
		}
		if (retry.maxAttempts < 1) {
			throw new IllegalStateException("mugsun.http.retry.max-attempts 至少是 1（1 表示不重试），现在是 "
				+ retry.maxAttempts);
		}
		requireNonNegative("retry.wait-duration", retry.waitDuration);
		if (bulkhead == null) {
			bulkhead = new Bulkhead();
		}
		if (bulkhead.maxConcurrentCalls < 1) {
			throw new IllegalStateException("mugsun.http.bulkhead.max-concurrent-calls 至少是 1，现在是 "
				+ bulkhead.maxConcurrentCalls);
		}
		requireNonNegative("bulkhead.max-wait-duration", bulkhead.maxWaitDuration);
		baseUrl = baseUrl == null ? "" : baseUrl.strip();
	}

	private static void requirePositive(String name, Duration value) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalStateException("mugsun.http." + name + " 必须大于 0");
		}
	}

	private static void requireNonNegative(String name, Duration value) {
		if (value == null || value.isNegative()) {
			throw new IllegalStateException("mugsun.http." + name + " 不能是负数");
		}
	}

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getBaseUrl() {
		return baseUrl;
	}

	public void setBaseUrl(String baseUrl) {
		this.baseUrl = baseUrl == null ? "" : baseUrl;
	}

	public Duration getConnectTimeout() {
		return connectTimeout;
	}

	public void setConnectTimeout(Duration connectTimeout) {
		this.connectTimeout = connectTimeout;
	}

	public Duration getReadTimeout() {
		return readTimeout;
	}

	public void setReadTimeout(Duration readTimeout) {
		this.readTimeout = readTimeout;
	}

	public Retry getRetry() {
		return retry;
	}

	public void setRetry(Retry retry) {
		this.retry = retry == null ? new Retry() : retry;
	}

	public Bulkhead getBulkhead() {
		return bulkhead;
	}

	public void setBulkhead(Bulkhead bulkhead) {
		this.bulkhead = bulkhead == null ? new Bulkhead() : bulkhead;
	}

	/** 重试策略：只对连接失败（ResourceAccessException）、5xx 与 429 重试，且默认只重试幂等方法 */
	public static class Retry {

		/** 总尝试次数上限（含首次），1 表示不重试 */
		private int maxAttempts = 3;

		/** 每次重试前的固定等待时长 */
		private Duration waitDuration = Duration.ofMillis(200);

		/** 非幂等方法（POST/PATCH 等）是否也参与重试，默认否（对方可能已执行过） */
		private boolean nonIdempotent = false;

		public int getMaxAttempts() {
			return maxAttempts;
		}

		public void setMaxAttempts(int maxAttempts) {
			this.maxAttempts = maxAttempts;
		}

		public Duration getWaitDuration() {
			return waitDuration;
		}

		public void setWaitDuration(Duration waitDuration) {
			this.waitDuration = waitDuration;
		}

		public boolean isNonIdempotent() {
			return nonIdempotent;
		}

		public void setNonIdempotent(boolean nonIdempotent) {
			this.nonIdempotent = nonIdempotent;
		}
	}

	/** 舱壁策略：与 boot 侧 resilience4j bulkhead 的 maxConcurrentCalls/maxWaitDuration 同名同义 */
	public static class Bulkhead {

		/** 同一个客户端同时在飞的调用上限 */
		private int maxConcurrentCalls = 100;

		/** 名额满时等待多久（0 = 立刻拒绝）；等不到抛 BulkheadFullException，且不算对端失败 */
		private Duration maxWaitDuration = Duration.ZERO;

		public int getMaxConcurrentCalls() {
			return maxConcurrentCalls;
		}

		public void setMaxConcurrentCalls(int maxConcurrentCalls) {
			this.maxConcurrentCalls = maxConcurrentCalls;
		}

		public Duration getMaxWaitDuration() {
			return maxWaitDuration;
		}

		public void setMaxWaitDuration(Duration maxWaitDuration) {
			this.maxWaitDuration = maxWaitDuration;
		}
	}
}
