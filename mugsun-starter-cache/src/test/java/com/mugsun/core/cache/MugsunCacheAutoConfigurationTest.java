package com.mugsun.core.cache;

import com.alicp.jetcache.CacheValueHolder;
import com.alicp.jetcache.support.Fastjson2ValueDecoder;
import com.alicp.jetcache.support.Fastjson2ValueEncoder;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** 自动配置生效断言：编解码 Bean 注册且往返、开关关闭退让、用户同名 Bean 优先。 */
class MugsunCacheAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunCacheAutoConfiguration.class));

	@Test
	void registersJsonCodecBeansThatRoundTrip() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(MugsunCacheProperties.class);
			Function<Object, byte[]> encoder = context.getBean("jsonValueEncoder", Fastjson2ValueEncoder.class);
			Function<byte[], Object> decoder = context.getBean("jsonValueDecoder", Fastjson2ValueDecoder.class);

			CacheValueHolder<String> holder = new CacheValueHolder<>("v1", 60_000);
			Object decoded = decoder.apply(encoder.apply(holder));
			assertThat(decoded).isInstanceOf(CacheValueHolder.class);
			CacheValueHolder<?> back = (CacheValueHolder<?>) decoded;
			assertThat(back.getValue()).isEqualTo("v1");
			assertThat(back.getExpireTime()).isEqualTo(holder.getExpireTime());
		});
	}

	@Test
	void disabledByProperty() {
		runner.withPropertyValues("mugsun.cache.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(MugsunCacheAutoConfiguration.class);
			assertThat(context).doesNotHaveBean("jsonValueEncoder");
			assertThat(context).doesNotHaveBean("jsonValueDecoder");
		});
	}

	@Test
	void userDefinedEncoderNameWins() {
		AtomicReference<Fastjson2ValueEncoder> custom = new AtomicReference<>();
		runner.withUserConfiguration(CustomEncoderConfig.class).run(context -> {
			custom.set(null);
			assertThat(context).hasBean("jsonValueEncoder");
			assertThat(context.getBean("jsonValueEncoder", Fastjson2ValueEncoder.class))
				.isSameAs(CustomEncoderConfig.CREATED.get());
			// decoder 不受影响，仍由本 starter 注册
			assertThat(context).hasBean("jsonValueDecoder");
		});
	}

	@Configuration(proxyBeanMethods = false)
	static class CustomEncoderConfig {
		static final AtomicReference<Fastjson2ValueEncoder> CREATED = new AtomicReference<>();

		@Bean(name = "jsonValueEncoder")
		Fastjson2ValueEncoder customJsonValueEncoder() {
			Fastjson2ValueEncoder bean = new Fastjson2ValueEncoder(true);
			CREATED.set(bean);
			return bean;
		}
	}
}
