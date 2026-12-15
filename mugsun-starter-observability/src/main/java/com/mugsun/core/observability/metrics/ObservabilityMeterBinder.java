package com.mugsun.core.observability.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * 指标装配标记：门控过滤器启用时给注册表打一个恒定为 1 的开关量 {@code mugsun.observability.actuator.guard.enabled}。
 * <p>它本身不暴露任何敏感信息，只用来在监控侧确认「这台实例的 Actuator 门控是开着的」；
 * 有没有 {@code MeterRegistry}、用哪种注册表（Simple/Prometheus）都由应用与 Boot 的装配决定，本类只绑定不创建。
 */
public final class ObservabilityMeterBinder implements MeterBinder {

	/** 开关量指标名 */
	public static final String GUARD_ENABLED_METRIC = "mugsun.observability.actuator.guard.enabled";

	@Override
	public void bindTo(MeterRegistry registry) {
		registry.gauge(GUARD_ENABLED_METRIC, 1);
	}
}
