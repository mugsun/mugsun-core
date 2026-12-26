package com.mugsun.core.cloud.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Mugsun 微服务云原生基座配置属性（前缀 {@code mugsun.cloud}）。
 */
@ConfigurationProperties(MugsunCloudProperties.PREFIX)
public class MugsunCloudProperties {

	public static final String PREFIX = "mugsun.cloud";

	/** 是否启用 Mugsun Cloud 自动装配 */
	private boolean enabled = true;

	/** LoadBalancer 本地开发优先路由配置 */
	private LoadBalancer loadbalancer = new LoadBalancer();

	/** Sentinel 限流熔断响应配置 */
	private Sentinel sentinel = new Sentinel();

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public LoadBalancer getLoadbalancer() {
		return loadbalancer;
	}

	public void setLoadbalancer(LoadBalancer loadbalancer) {
		this.loadbalancer = loadbalancer == null ? new LoadBalancer() : loadbalancer;
	}

	public Sentinel getSentinel() {
		return sentinel;
	}

	public void setSentinel(Sentinel sentinel) {
		this.sentinel = sentinel == null ? new Sentinel() : sentinel;
	}

	public static class LoadBalancer {

		/** 是否启用开发期优先 IP 路由策略 */
		private boolean priorIpEnabled = true;

		/**
		 * 优先选中的实例主机/IP 通配符列表（支持 {@code *}，例如 {@code 192.0.2.*}、{@code 198.51.100.*}）。
		 * 命中至少一个实例时优先路由至命中集合；未命中任何实例时自动回退至全部健康实例，避免 503。
		 */
		private List<String> priorIpPattern = new ArrayList<>();

		public boolean isPriorIpEnabled() {
			return priorIpEnabled;
		}

		public void setPriorIpEnabled(boolean priorIpEnabled) {
			this.priorIpEnabled = priorIpEnabled;
		}

		public List<String> getPriorIpPattern() {
			return priorIpPattern;
		}

		public void setPriorIpPattern(List<String> priorIpPattern) {
			this.priorIpPattern = priorIpPattern == null ? new ArrayList<>() : new ArrayList<>(priorIpPattern);
		}
	}

	public static class Sentinel {

		/** 是否注册统一多语言 429 JSON 响应的 {@code BlockExceptionHandler} */
		private boolean blockHandlerEnabled = true;

		/** 限流响应头 {@code Retry-After} 的建议重试秒数（{@code <= 0} 时不写该响应头） */
		private int retryAfterSeconds = 1;

		public boolean isBlockHandlerEnabled() {
			return blockHandlerEnabled;
		}

		public void setBlockHandlerEnabled(boolean blockHandlerEnabled) {
			this.blockHandlerEnabled = blockHandlerEnabled;
		}

		public int getRetryAfterSeconds() {
			return retryAfterSeconds;
		}

		public void setRetryAfterSeconds(int retryAfterSeconds) {
			this.retryAfterSeconds = retryAfterSeconds;
		}
	}
}
