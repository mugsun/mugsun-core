package com.mugsun.core.observability.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * 端点暴露的安全默认值：只暴露探活用的 {@code health,info}，Prometheus 指标导出默认关闭。
 * <p>这组默认值排在所有配置来源的最后（{@code addLast}），应用在 YAML/环境变量/命令行里显式写了同名项就以
 * 应用的为准；想暴露 {@code metrics}/{@code prometheus} 必须显式打开，并仍会经过门控过滤器鉴权。
 * {@code mugsun.observability.enabled=false} 时不注入任何默认值（连同门控过滤器一起关掉的语义由自动配置负责）。
 */
public class ObservabilityEnvironmentPostProcessor implements EnvironmentPostProcessor {

	/** 属性源名字：排查配置来源时（/actuator/env 等）能看出这两项是基座给的安全默认 */
	public static final String PROPERTY_SOURCE_NAME = "mugsunObservabilityDefaults";

	private static final Map<String, Object> DEFAULTS = Map.of(
			"management.endpoints.web.exposure.include", "health,info",
			"management.prometheus.metrics.export.enabled", false);

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		if (environment.getPropertySources().contains(PROPERTY_SOURCE_NAME)) {
			return;
		}
		Boolean enabled = environment.getProperty("mugsun.observability.enabled", Boolean.class);
		if (Boolean.FALSE.equals(enabled)) {
			return;
		}
		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, DEFAULTS));
	}
}
