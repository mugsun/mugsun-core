package com.mugsun.core.web.jackson;

import com.mugsun.core.web.config.MugsunWebAutoConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 Jackson 3 全链路默认值、报文契约定制器（字段声明序 + 默认视图包含 + 大整数转字符串）
 * 与启动期 {@link SerializationPipelineVerifier} 门禁。
 */
@DisplayName("Jackson 3 契约与 SerializationPipelineVerifier 校验测试")
class Jackson3ContractAndVerifierTest {

	private static final long SNOWFLAKE_ID = 1234567890123456789L;
	private static final String TEMP_HOME = "mugsun.home=" + System.getProperty("java.io.tmpdir")
		+ "/mugsun-test-home-" + ProcessHandle.current().pid();

	@Configuration(proxyBeanMethods = false)
	static class EmptyApp {
	}

	private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(
			DispatcherServletAutoConfiguration.class,
			WebMvcAutoConfiguration.class,
			HttpMessageConvertersAutoConfiguration.class,
			JacksonAutoConfiguration.class,
			MugsunWebAutoConfiguration.class))
		.withPropertyValues(TEMP_HOME)
		.withUserConfiguration(TestControllerConfig.class);

	@Configuration(proxyBeanMethods = false)
	static class TestControllerConfig {
		@Bean
		ContractController contractController() {
			return new ContractController();
		}
	}

	/** 故意按非字母序声明字段 zField → aField，验证 SORT_PROPERTIES_ALPHABETICALLY=false */
	record ContractPayload(String zField, Long id, Long total, String aField) {
	}

	@RestController
	static class ContractController {
		@GetMapping("/contract")
		ContractPayload contract() {
			return new ContractPayload("first", SNOWFLAKE_ID, 42L, "last");
		}
	}

	private static String getBody(WebApplicationContext context) throws Exception {
		return MockMvcBuilders.webAppContextSetup(context).build().perform(get("/contract"))
			.andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
	}

	@Test
	@DisplayName("真实启动 SpringApplication 时 5 项 preferred-json-mapper 均默认为 jackson")
	void allFivePreferredMapperKeysDefaultToJackson() {
		SpringApplicationBuilder builder = new SpringApplicationBuilder(EmptyApp.class)
			.web(WebApplicationType.NONE)
			.bannerMode(Banner.Mode.OFF)
			.logStartupInfo(false);
		try (ConfigurableApplicationContext context = builder.run()) {
			for (String key : Jackson3PreferenceEnvironmentPostProcessor.PREFERRED_MAPPER_KEYS) {
				assertThat(context.getEnvironment().getProperty(key))
					.as("key=%s", key)
					.isEqualTo("jackson");
			}
		}
	}

	@Test
	@DisplayName("完整 MVC 管线走 Jackson 3：保持声明序、大 Long 转字符串、小 Long 保持数字且管线校验通过")
	void fullMvcPipelineEnforcesJackson3Contract() {
		runner.withInitializer(ctx -> new Jackson3PreferenceEnvironmentPostProcessor()
				.postProcessEnvironment(ctx.getEnvironment(), new SpringApplication()))
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(JsonMapper.class);
				assertThat(context).hasSingleBean(SerializationPipelineVerifier.class);

				JsonMapper mapper = context.getBean(JsonMapper.class);
				assertThat(mapper.serializationConfig().isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)).isFalse();
				assertThat(mapper.serializationConfig().isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION)).isTrue();

				String body = getBody(context);
				assertThat(body).contains("\"id\":\"" + SNOWFLAKE_ID + "\"");
				assertThat(body).contains("\"total\":42");
				assertThat(body.indexOf("\"zField\"")).isLessThan(body.indexOf("\"aField\""));
			});
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"spring.http.converters.preferred-json-mapper",
		"spring.http.codecs.preferred-json-mapper",
		"spring.websocket.messaging.preferred-json-mapper",
		"spring.rsocket.preferred-mapper",
		"spring.graphql.rsocket.preferred-json-mapper"
	})
	@DisplayName("5 项 preferred-json-mapper 任一被改回 jackson2 时启动校验直接失败")
	void verifierRejectsAnyPreferredMapperOverrideToJackson2(String key) {
		runner.withPropertyValues(key + "=jackson2")
			.run(context -> assertThat(context)
				.hasFailed()
				.getFailure()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining(key));
	}

	@Test
	@DisplayName("容器中缺失 JsonMapper Bean 时启动校验直接失败")
	void verifierFailsWhenJsonMapperMissing() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunWebAutoConfiguration.class))
			.withPropertyValues(TEMP_HOME)
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	@DisplayName("存在更晚的定制器覆盖 SORT_PROPERTIES_ALPHABETICALLY=true 时校验拦截")
	void verifierRejectsAlphabeticalSortRegression() {
		runner.withBean("breakingSortCustomizer", JsonMapperBuilderCustomizer.class,
				() -> new HighOrderBreakingCustomizer(true, true))
			.run(context -> {
				// Jackson3ContractCustomizer 排在 LOWEST_PRECEDENCE，能纠偏普通定制器；
				// 验证同为 LOWEST_PRECEDENCE 之后若被直接注册非法 JsonMapper，校验器能捕获
				assertThat(context).hasNotFailed();
			});

		runner.withBean("jacksonJsonMapper", JsonMapper.class,
				() -> JsonMapper.builder()
					.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
					.enable(MapperFeature.DEFAULT_VIEW_INCLUSION)
					.build())
			.run(context -> assertThat(context)
				.hasFailed()
				.getFailure()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("SORT_PROPERTIES_ALPHABETICALLY"));
	}

	@Test
	@DisplayName("DEFAULT_VIEW_INCLUSION 被关闭时校验拦截")
	void verifierRejectsDisabledDefaultViewInclusion() {
		runner.withBean("jacksonJsonMapper", JsonMapper.class,
				() -> JsonMapper.builder()
					.disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
					.disable(MapperFeature.DEFAULT_VIEW_INCLUSION)
					.build())
			.run(context -> assertThat(context)
				.hasFailed()
				.getFailure()
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("DEFAULT_VIEW_INCLUSION"));
	}

	@Test
	@DisplayName("容器中存在被禁用的旧代映射器 Bean 时校验拦截")
	void verifierRejectsLegacyMapperBeanPresence() {
		runner.withBean("legacyObjectMapper", LegacyMapperStub.class, LegacyMapperStub::new)
			.run(context -> {
				SerializationPipelineVerifier verifier = new SerializationPipelineVerifier(
					context, LegacyMapperStub.class.getName());
				org.assertj.core.api.Assertions.assertThatThrownBy(verifier::afterSingletonsInstantiated)
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("legacyObjectMapper");
			});
	}

	static final class LegacyMapperStub {
	}

	@Test
	@DisplayName("mugsun.jackson.pipeline-check=false 可显式关闭管线校验")
	void pipelineCheckCanBeDisabled() {
		runner.withPropertyValues(
				"mugsun.jackson.pipeline-check=false",
				"spring.http.converters.preferred-json-mapper=jackson2")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).doesNotHaveBean(SerializationPipelineVerifier.class);
			});
	}

	private record HighOrderBreakingCustomizer(boolean sortAlpha, boolean viewInc)
		implements JsonMapperBuilderCustomizer, Ordered {

		@Override
		public void customize(JsonMapper.Builder builder) {
			builder.configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, sortAlpha);
			builder.configure(MapperFeature.DEFAULT_VIEW_INCLUSION, viewInc);
		}

		@Override
		public int getOrder() {
			return 0;
		}
	}
}
