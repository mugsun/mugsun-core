package com.mugsun.core.cache;

import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 开发兜底后处理器：非生产强制 mock 生效、生产 veto、never、别名键兼容、auto 探测不到才兜底。 */
class JetCacheDevFallbackEnvironmentPostProcessorTest {

	private final JetCacheDevFallbackEnvironmentPostProcessor processor =
		new JetCacheDevFallbackEnvironmentPostProcessor(LogFactory.getLog(JetCacheDevFallbackEnvironmentPostProcessorTest.class));

	private static StandardEnvironment env(String profile, Map<String, Object> cfg) {
		StandardEnvironment env = new StandardEnvironment();
		env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
		env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		env.setActiveProfiles(profile);
		env.getPropertySources().addFirst(new MapPropertySource("cfg", cfg));
		return env;
	}

	@Test
	void mockModeInDevAppliesMockType() {
		StandardEnvironment env = env("dev", Map.of("mugsun.cache.dev-fallback-mode", "mock"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.type")).isEqualTo("mock");
		assertThat(env.getProperty(JetCacheDevFallbackEnvironmentPostProcessor.APPLIED_KEY)).isEqualTo("true");
		assertThat(env.getPropertySources().contains(JetCacheDevFallbackEnvironmentPostProcessor.SOURCE)).isTrue();
	}

	@Test
	void mockModeInProdIsIgnored() {
		StandardEnvironment env = env("prod", Map.of("mugsun.cache.dev-fallback-mode", "mock"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheDevFallbackEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void prodVetoWinsEvenWithDevProfile() {
		StandardEnvironment env = env("dev,prod", Map.of("mugsun.cache.dev-fallback-mode", "mock"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheDevFallbackEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void neverModeInDevDoesNotApply() {
		StandardEnvironment env = env("dev", Map.of("mugsun.cache.dev-fallback-mode", "never"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheDevFallbackEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void legacyModeKeyStillHonored() {
		StandardEnvironment env = env("local", Map.of("mugsun.redis.mode", "fallback"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.type")).isEqualTo("mock");
	}

	@Test
	void autoModeAppliesMockWhenRedisUnreachable() {
		// localhost:1 无监听、连接立刻被拒，探测确定性失败
		StandardEnvironment env = env("test", Map.of(
			"spring.data.redis.host", "localhost",
			"spring.data.redis.port", "1"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.type")).isEqualTo("mock");
	}

	@Test
	void disabledSkipsEverything() {
		StandardEnvironment env = env("dev", Map.of(
			"mugsun.cache.enabled", "false",
			"mugsun.cache.dev-fallback-mode", "mock"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheDevFallbackEnvironmentPostProcessor.SOURCE)).isFalse();
	}
}
