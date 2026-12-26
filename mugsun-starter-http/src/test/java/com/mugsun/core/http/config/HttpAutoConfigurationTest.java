package com.mugsun.core.http.config;

import com.mugsun.core.http.HttpClientFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** 工厂 Bean 装配与总开关（照 trace starter 的装配测试形态） */
class HttpAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunHttpAutoConfiguration.class));

	@Test
	void factoryBeanRegisteredByDefault() {
		runner.run(context -> assertThat(context).hasSingleBean(HttpClientFactory.class));
	}

	@Test
	void factoryBeanAbsentWhenDisabled() {
		runner.withPropertyValues("mugsun.http.enabled=false")
			.run(context -> assertThat(context).doesNotHaveBean(HttpClientFactory.class));
	}

	@Test
	void invalidTimeoutIsRejectedAtBinding() {
		runner.withPropertyValues("mugsun.http.connect-timeout=0s")
			.run(context -> assertThat(context).hasFailed());
	}
}
