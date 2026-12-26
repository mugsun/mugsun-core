package com.mugsun.core.cloud.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.util.ClassUtils;

import java.util.Map;

/**
 * OpenFeign 5.x + Spring Boot 4 Jackson 3 装配兼容后处理器。
 * <p>Spring Cloud OpenFeign 5.x 的 {@code PageJacksonModule}/{@code SortJacksonModule} 基于 Jackson 3 的
 * {@code tools.jackson.databind.JacksonModule} 实现。当应用类路径上存在 Jackson 3 时保持上游默认开启，
 * 确保分页与排序模型自动接入 Boot 4 {@code JsonMapper} 与 {@code FeignHttpMessageConverters}；
 * 当类路径缺少 Jackson 3（例如仅做轻量发现的无 Jackson 客户端）时，在最低优先级写入默认关闭开关，
 * 避免因缺少 {@code JacksonModule} 导致上下文启动失败。
 */
public class FeignJacksonEnvPostProcessor implements EnvironmentPostProcessor, Ordered {

	/** OpenFeign 分页与排序 Jackson 模块自动装配开关 */
	public static final String FEIGN_JACKSON_KEY = "spring.cloud.openfeign.autoconfiguration.jackson.enabled";

	/** Jackson 3 模块基类（OpenFeign 5.x PageJacksonModule 的直接父类） */
	static final String JACKSON3_MODULE_CLASS = "tools.jackson.databind.JacksonModule";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		ClassLoader classLoader = application == null ? getClass().getClassLoader() : application.getClassLoader();
		applyDefault(environment, classLoader);
	}

	void applyDefault(ConfigurableEnvironment environment, ClassLoader classLoader) {
		if (ClassUtils.isPresent(JACKSON3_MODULE_CLASS, classLoader)) {
			return;
		}
		Map<String, Object> defaults = Map.of(FEIGN_JACKSON_KEY, Boolean.FALSE.toString());
		DefaultPropertiesPropertySource.addOrMerge(defaults, environment.getPropertySources());
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE;
	}
}
