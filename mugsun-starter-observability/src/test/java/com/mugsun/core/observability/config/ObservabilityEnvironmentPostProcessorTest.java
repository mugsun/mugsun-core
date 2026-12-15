package com.mugsun.core.observability.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端点默认面：缺省只暴露 health,info 且 Prometheus 导出关；应用显式配置优先；总开关关时不补任何默认。
 */
class ObservabilityEnvironmentPostProcessorTest {

	private final ObservabilityEnvironmentPostProcessor processor = new ObservabilityEnvironmentPostProcessor();

	@Test
	@DisplayName("缺省补 health,info 暴露面并关 Prometheus 导出")
	void defaultsApplied() {
		MockEnvironment environment = new MockEnvironment();
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,info");
		assertThat(environment.getProperty("management.prometheus.metrics.export.enabled", Boolean.class))
				.isFalse();
		assertThat(environment.getPropertySources().contains(
				ObservabilityEnvironmentPostProcessor.PROPERTY_SOURCE_NAME)).isTrue();
	}

	@Test
	@DisplayName("应用显式配置优先，不被默认值覆盖")
	void explicitWins() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty("management.endpoints.web.exposure.include", "health,info,metrics,prometheus")
				.withProperty("management.prometheus.metrics.export.enabled", "true");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
				.isEqualTo("health,info,metrics,prometheus");
		assertThat(environment.getProperty("management.prometheus.metrics.export.enabled", Boolean.class))
				.isTrue();
	}

	@Test
	@DisplayName("mugsun.observability.enabled=false 时不补默认")
	void disabledSkipsDefaults() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty("mugsun.observability.enabled", "false");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isNull();
		assertThat(environment.getPropertySources().contains(
				ObservabilityEnvironmentPostProcessor.PROPERTY_SOURCE_NAME)).isFalse();
	}

	@Test
	@DisplayName("重复执行幂等：属性源只加一次")
	void idempotent() {
		MockEnvironment environment = new MockEnvironment();
		processor.postProcessEnvironment(environment, null);
		processor.postProcessEnvironment(environment, null);
		long count = environment.getPropertySources().stream()
				.filter(source -> source.getName().equals(
						ObservabilityEnvironmentPostProcessor.PROPERTY_SOURCE_NAME))
				.count();
		assertThat(count).isEqualTo(1);
	}
}
