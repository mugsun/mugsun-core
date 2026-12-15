package com.mugsun.core.trace.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 链路追踪配置（前缀 {@code mugsun.trace}）。全部留空也能用：默认对每个请求定一个编号，
 * 放进 {@code X-Trace-Id} 请求头与 MDC，并在带 {@code traceparent} 时接上上游链路。
 *
 * <pre>
 * mugsun:
 *   trace:
 *     enabled: true        # 总开关（关掉以后不注册任何过滤器，请求编号行为退回没有本模块时）
 *     sampled: true        # 上游没带 traceparent 时的默认采样标志（traceparent 末尾 01/00）
 *     otlp:
 *       enabled: false     # 开了才把 span 按 OTLP 发出去（默认关，不主动连任何收集器）
 *       endpoint: http://localhost:4318/v1/traces
 *       timeout: 10s
 * </pre>
 */
@ConfigurationProperties(prefix = "mugsun.trace")
public class TraceProperties {

	/** 总开关，默认开启（与本仓其它 starter 的 enabled 默认值一致） */
	private boolean enabled = true;

	/**
	 * 默认采样标志：上游请求没带 {@code traceparent} 时用它决定本段 flags（{@code true}→{@code 01}）。
	 * 上游带了 {@code traceparent} 时尊重上游，不被这里覆盖。
	 */
	private boolean sampled = true;

	/** OTLP 导出（默认关）：开了之后 observation 落成的 span 经 OTLP HTTP 发往收集器 */
	private Otlp otlp = new Otlp();

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isSampled() {
		return sampled;
	}

	public void setSampled(boolean sampled) {
		this.sampled = sampled;
	}

	public Otlp getOtlp() {
		return otlp;
	}

	public void setOtlp(Otlp otlp) {
		this.otlp = otlp == null ? new Otlp() : otlp;
	}

	/** OTLP 导出子配置 */
	public static class Otlp {

		/** 是否启用 OTLP 导出，默认关。关着时本模块不连任何收集器、不建任何导出器对象 */
		private boolean enabled = false;

		/** 收集器入口（OTLP HTTP 的 traces 地址），默认本机标准端口 */
		private String endpoint = "http://localhost:4318/v1/traces";

		/** 服务名，发出去的 span 带 {@code service.name}；留空时取 {@code spring.application.name}，再空用 {@code mugsun} */
		private String serviceName = "";

		/** 导出时的超时 */
		private Duration timeout = Duration.ofSeconds(10);

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public String getEndpoint() {
			return endpoint;
		}

		public void setEndpoint(String endpoint) {
			this.endpoint = endpoint;
		}

		public String getServiceName() {
			return serviceName;
		}

		public void setServiceName(String serviceName) {
			this.serviceName = serviceName == null ? "" : serviceName;
		}

		public Duration getTimeout() {
			return timeout;
		}

		public void setTimeout(Duration timeout) {
			this.timeout = timeout;
		}
	}
}
