package com.mugsun.core.doc.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文档门控默认值：prod 默认关 springdoc、非 prod 不动、显式配置优先、enabled-in-prod 放行、总开关关时各环境都关。
 */
class DocEnvironmentPostProcessorTest {

	private final DocEnvironmentPostProcessor processor = new DocEnvironmentPostProcessor();

	@Test
	@DisplayName("prod 下补 springdoc 关闭默认")
	void prodDisables() {
		MockEnvironment environment = new MockEnvironment();
		environment.setActiveProfiles("prod");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("springdoc.api-docs.enabled", Boolean.class)).isFalse();
		assertThat(environment.getProperty("springdoc.swagger-ui.enabled", Boolean.class)).isFalse();
	}

	@Test
	@DisplayName("非 prod 不补任何默认（开发默认开文档）")
	void nonProdUntouched() {
		MockEnvironment environment = new MockEnvironment();
		environment.setActiveProfiles("dev");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("springdoc.api-docs.enabled")).isNull();
		assertThat(environment.getPropertySources().contains(
				DocEnvironmentPostProcessor.PROPERTY_SOURCE_NAME)).isFalse();
	}

	@Test
	@DisplayName("prod 下应用显式打开优先，不被覆盖")
	void explicitWinsInProd() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty("springdoc.api-docs.enabled", "true")
				.withProperty("springdoc.swagger-ui.enabled", "true");
		environment.setActiveProfiles("prod");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("springdoc.api-docs.enabled", Boolean.class)).isTrue();
		assertThat(environment.getProperty("springdoc.swagger-ui.enabled", Boolean.class)).isTrue();
	}

	@Test
	@DisplayName("prod 下 mugsun.doc.enabled-in-prod=true 时不补关闭默认")
	void enabledInProdOptOut() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty("mugsun.doc.enabled-in-prod", "true");
		environment.setActiveProfiles("prod");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("springdoc.api-docs.enabled")).isNull();
	}

	@Test
	@DisplayName("mugsun.doc.enabled=false 时各环境都补关闭默认（关掉本模块等于关文档）")
	void moduleDisabledDisablesEverywhere() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty("mugsun.doc.enabled", "false");
		environment.setActiveProfiles("dev");
		processor.postProcessEnvironment(environment, null);
		assertThat(environment.getProperty("springdoc.api-docs.enabled", Boolean.class)).isFalse();
		assertThat(environment.getProperty("springdoc.swagger-ui.enabled", Boolean.class)).isFalse();
	}

	@Test
	@DisplayName("重复执行幂等：属性源只加一次")
	void idempotent() {
		MockEnvironment environment = new MockEnvironment();
		environment.setActiveProfiles("prod");
		processor.postProcessEnvironment(environment, null);
		processor.postProcessEnvironment(environment, null);
		long count = environment.getPropertySources().stream()
				.filter(source -> source.getName().equals(DocEnvironmentPostProcessor.PROPERTY_SOURCE_NAME))
				.count();
		assertThat(count).isEqualTo(1);
	}
}
