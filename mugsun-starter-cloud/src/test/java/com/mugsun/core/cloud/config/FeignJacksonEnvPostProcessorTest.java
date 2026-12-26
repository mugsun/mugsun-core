package com.mugsun.core.cloud.config;

import feign.RequestTemplate;
import feign.Response;
import feign.codec.Decoder;
import feign.codec.Encoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.springframework.cloud.openfeign.FeignClientsConfiguration;
import org.springframework.cloud.openfeign.support.FeignHttpMessageConverters;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@link FeignJacksonEnvPostProcessor} 与 Spring Cloud OpenFeign 5.x + Boot 4.1.3 Jackson 3 集成兼容。
 */
@DisplayName("OpenFeign 5.x + Jackson 3 装配兼容测试")
class FeignJacksonEnvPostProcessorTest {

	@Test
	@DisplayName("FeignJacksonEnvPostProcessor 已在 META-INF/spring.factories 登记")
	void registeredInSpringFactories() {
		assertThat(SpringFactoriesLoader.loadFactoryNames(EnvironmentPostProcessor.class, getClass().getClassLoader()))
			.contains(FeignJacksonEnvPostProcessor.class.getName());
	}

	record SampleDto(String name, int count) {
	}

	@Test
	@DisplayName("Jackson 3 在场时不关闭 OpenFeign Jackson 装配，且 Feign 编解码器走 Jackson 3 端到端生效")
	void leavesEnabledWhenJackson3PresentAndConvertersUseJackson3() {
		StandardEnvironment env = new StandardEnvironment();
		new FeignJacksonEnvPostProcessor().applyDefault(env, getClass().getClassLoader());
		assertThat(env.getProperty(FeignJacksonEnvPostProcessor.FEIGN_JACKSON_KEY)).isNull();

		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
				JacksonAutoConfiguration.class,
				HttpMessageConvertersAutoConfiguration.class,
				FeignAutoConfiguration.class))
			.withUserConfiguration(FeignClientsConfiguration.class)
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(JsonMapper.class);
				assertThat(context).hasSingleBean(FeignHttpMessageConverters.class);

				FeignHttpMessageConverters converters = context.getBean(FeignHttpMessageConverters.class);
				assertThat(converters.getConverters())
					.anyMatch(c -> c instanceof JacksonJsonHttpMessageConverter);

				Encoder encoder = context.getBean(Encoder.class);
				Decoder decoder = context.getBean(Decoder.class);
				RequestTemplate template = new RequestTemplate();
				encoder.encode(new SampleDto("mugsun", 5), SampleDto.class, template);
				byte[] encoded = template.body();
				assertThat(new String(encoded, StandardCharsets.UTF_8))
					.contains("\"name\":\"mugsun\"", "\"count\":5");

				Response response = Response.builder()
					.status(200)
					.reason("OK")
					.request(feign.Request.create(feign.Request.HttpMethod.GET, "http://demo/dto",
						Map.of(), null, StandardCharsets.UTF_8, null))
					.headers(Map.of("Content-Type", List.of("application/json")))
					.body(encoded)
					.build();
				SampleDto decoded = (SampleDto) decoder.decode(response, SampleDto.class);
				assertThat(decoded).isEqualTo(new SampleDto("mugsun", 5));
			});
	}

	@Test
	@DisplayName("Jackson 3 缺席时写入最低优先级默认关闭开关，用户显式配置优先")
	void disablesByDefaultWhenJackson3Absent() {
		FilteredClassLoader withoutJackson3 = new FilteredClassLoader("tools.jackson.databind.JacksonModule");

		StandardEnvironment env = new StandardEnvironment();
		new FeignJacksonEnvPostProcessor().applyDefault(env, withoutJackson3);
		assertThat(env.getProperty(FeignJacksonEnvPostProcessor.FEIGN_JACKSON_KEY)).isEqualTo("false");

		StandardEnvironment userOverride = new StandardEnvironment();
		userOverride.getPropertySources().addFirst(
			new MapPropertySource("app", Map.of(FeignJacksonEnvPostProcessor.FEIGN_JACKSON_KEY, "true")));
		new FeignJacksonEnvPostProcessor().applyDefault(userOverride, withoutJackson3);
		assertThat(userOverride.getProperty(FeignJacksonEnvPostProcessor.FEIGN_JACKSON_KEY)).isEqualTo("true");
	}
}
