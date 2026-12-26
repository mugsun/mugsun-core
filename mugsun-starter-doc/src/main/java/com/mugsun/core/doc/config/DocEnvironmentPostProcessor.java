package com.mugsun.core.doc.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * 文档门控默认值：{@code prod} 下关掉 springdoc 本身，或应用把 {@code mugsun.doc.enabled} 关掉时同样关掉。
 * <p>这组默认值排在所有配置来源的最后（{@code addLast}），应用在 YAML/环境变量里显式写了
 * {@code springdoc.api-docs.enabled} 就以应用的为准；生产确需开文档时显式配置打开，
 * 或把 {@code mugsun.doc.enabled-in-prod} 设为 {@code true}（不再补关闭默认值）。
 * 非 prod 且未关总开关时本类什么都不做，不影响开发环境默认开文档的习惯。
 */
public class DocEnvironmentPostProcessor implements EnvironmentPostProcessor {

	/** 属性源名字：排查配置来源时能看出这两项是文档模块给的门控默认 */
	public static final String PROPERTY_SOURCE_NAME = "mugsunDocDefaults";

	private static final Map<String, Object> DISABLED = Map.of(
			"springdoc.api-docs.enabled", false,
			"springdoc.swagger-ui.enabled", false);

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		if (environment.getPropertySources().contains(PROPERTY_SOURCE_NAME)) {
			return;
		}
		if (!shouldDisable(environment)) {
			return;
		}
		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, DISABLED));
	}

	private boolean shouldDisable(ConfigurableEnvironment environment) {
		Boolean enabled = environment.getProperty("mugsun.doc.enabled", Boolean.class);
		if (Boolean.FALSE.equals(enabled)) {
			return true;
		}
		if (!isProd(environment)) {
			return false;
		}
		Boolean enabledInProd = environment.getProperty("mugsun.doc.enabled-in-prod", Boolean.class);
		return !Boolean.TRUE.equals(enabledInProd);
	}

	private boolean isProd(ConfigurableEnvironment environment) {
		for (String profile : environment.getActiveProfiles()) {
			if ("prod".equalsIgnoreCase(profile)) {
				return true;
			}
		}
		return false;
	}
}
