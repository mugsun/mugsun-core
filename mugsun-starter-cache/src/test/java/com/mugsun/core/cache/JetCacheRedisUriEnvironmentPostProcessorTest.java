package com.mugsun.core.cache;

import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** URI 合成后处理器：多环境来源收敛、显式 uri 旁路核对、开关与兜底值。 */
class JetCacheRedisUriEnvironmentPostProcessorTest {

	private final JetCacheRedisUriEnvironmentPostProcessor processor =
		new JetCacheRedisUriEnvironmentPostProcessor(LogFactory.getLog(JetCacheRedisUriEnvironmentPostProcessorTest.class));

	private static StandardEnvironment envWithoutSystemSources(Map<String, Object> cfg) {
		StandardEnvironment env = new StandardEnvironment();
		env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
		env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		env.getPropertySources().addFirst(new MapPropertySource("cfg", cfg));
		return env;
	}

	@Test
	void synthesizesEncodedUriFromSpringDataRedis() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.host", "r.local",
			"spring.data.redis.port", "56379",
			"spring.data.redis.password", "a@b%c/d",
			"spring.data.redis.database", "3",
			"jetcache.remote.default.type", "redis.lettuce"));
		processor.postProcessEnvironment(env, null);
		String uri = env.getProperty("jetcache.remote.default.uri");
		assertThat(uri).isEqualTo("redis://:a%40b%25c%2Fd@r.local:56379/3");
		JetCacheRedisUri.assertRoundTrip(uri, "r.local", 56379, "a@b%c/d", 3);
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isTrue();
	}

	@Test
	void fallsBackToEnvChainAndConfiguredDefaults() {
		// host/port 走环境变量兜底链，database 走 mugsun.cache.default-redis-database
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"REDIS_HOST", "env-host",
			"REDIS_PORT", "6381",
			"mugsun.cache.default-redis-database", "5",
			"jetcache.remote.default.type", "redis.lettuce"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri"))
			.isEqualTo("redis://env-host:6381/5");
	}

	@Test
	void explicitUriIsPreservedAboveSynthesizedSource() {
		// 显式高优先级来源（模拟命令行/系统属性）不得被合成值覆盖，但仍须与 spring.data.redis 回解析一致
		StandardEnvironment env = new StandardEnvironment();
		env.getPropertySources().addFirst(new MapPropertySource("explicit", Map.of(
			"spring.data.redis.host", "redis.local",
			"spring.data.redis.port", "6379",
			"spring.data.redis.password", "p@ss",
			"spring.data.redis.database", "3",
			"jetcache.remote.default.uri", "redis://:p%40ss@redis.local:6379/3")));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri"))
			.isEqualTo("redis://:p%40ss@redis.local:6379/3");
	}

	@Test
	void explicitUriMismatchingSpringDataRedisIsRejected() {
		StandardEnvironment env = new StandardEnvironment();
		env.getPropertySources().addFirst(new MapPropertySource("explicit", Map.of(
			"spring.data.redis.host", "redis.local",
			"spring.data.redis.port", "6379",
			"spring.data.redis.password", "a@b",
			"spring.data.redis.database", "3",
			"jetcache.remote.default.uri", "redis://:a@b@redis.local:6379/3")));
		assertThatThrownBy(() -> processor.postProcessEnvironment(env, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("拒绝启动");
	}

	@Test
	void skipsWhenRemoteIsMock() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.host", "localhost",
			"spring.data.redis.password", "a@b",
			"jetcache.remote.default.type", "mock",
			"jetcache.remote.default.uri", "redis://keep-me:6379/3"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri")).isEqualTo("redis://keep-me:6379/3");
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void skipsWhenStarterDisabled() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.host", "r.local",
			"spring.data.redis.password", "a@b",
			"mugsun.cache.enabled", "false"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void skipsSynthesisWhenUriSynthesisDisabled() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.host", "r.local",
			"spring.data.redis.password", "a@b",
			"mugsun.cache.uri-synthesis-enabled", "false",
			"jetcache.remote.default.uri", "redis://keep-me:6379/3"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
		assertThat(env.getProperty("jetcache.remote.default.uri")).isEqualTo("redis://keep-me:6379/3");
	}

	@Test
	void failsFastWhenPasswordSetButHostMissing() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.password", "s3cret@x"));
		assertThatThrownBy(() -> processor.postProcessEnvironment(env, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("host")
			.hasMessageNotContaining("s3cret");
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void failsFastWhenPasswordPlaceholderUnresolved() {
		Map<String, Object> cfg = new HashMap<>();
		cfg.put("spring.data.redis.host", "redis.local");
		cfg.put("spring.data.redis.port", "6379");
		cfg.put("spring.data.redis.database", "3");
		cfg.put("spring.data.redis.password", "${REDIS_PASSWORD}");
		cfg.put("jetcache.remote.default.type", "redis.lettuce");
		cfg.put("jetcache.remote.default.uri", "redis://keep-existing:6379/3");
		StandardEnvironment env = envWithoutSystemSources(cfg);
		assertThatThrownBy(() -> processor.postProcessEnvironment(env, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("口令");
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void invalidPortFailsFast() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"spring.data.redis.host", "localhost",
			"spring.data.redis.port", "not-a-port",
			"jetcache.remote.default.type", "redis.lettuce"));
		assertThatThrownBy(() -> processor.postProcessEnvironment(env, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("port");
	}
}
