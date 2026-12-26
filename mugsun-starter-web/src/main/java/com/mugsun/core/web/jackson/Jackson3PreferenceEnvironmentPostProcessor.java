package com.mugsun.core.web.jackson;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Jackson 3 全链路默认值：显式将 Spring Boot 4 的 5 项传输链路首选 JSON 实现锁定为 {@code jackson}（Jackson 3），
 * 与 {@link SerializationPipelineVerifier} 校验的键集合一一对应。
 * <p>通过最低优先级的默认属性源写入：不覆盖应用显式配置；若下游误将任一链路改回 {@code jackson2}，
 * 启动期 {@link SerializationPipelineVerifier} 将立即拦截并报错。
 */
public class Jackson3PreferenceEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

	/** 5 条传输链路的首选 JSON 映射器配置键（RSocket 键名不含 json 段） */
	public static final String[] PREFERRED_MAPPER_KEYS = {
		"spring.http.converters.preferred-json-mapper",
		"spring.http.codecs.preferred-json-mapper",
		"spring.websocket.messaging.preferred-json-mapper",
		"spring.rsocket.preferred-mapper",
		"spring.graphql.rsocket.preferred-json-mapper"
	};

	public static final String EXPECTED_MAPPER = "jackson";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		Map<String, Object> defaults = new LinkedHashMap<>();
		for (String key : PREFERRED_MAPPER_KEYS) {
			defaults.put(key, EXPECTED_MAPPER);
		}
		DefaultPropertiesPropertySource.addOrMerge(defaults, environment.getPropertySources());
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE;
	}
}
