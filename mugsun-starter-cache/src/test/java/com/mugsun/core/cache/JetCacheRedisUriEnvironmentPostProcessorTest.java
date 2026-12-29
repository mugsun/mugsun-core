package com.mugsun.core.cache;

import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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

	@Test
	void runsAfterConfigDataAndAfterDevFallback() {
		// 必须排在 ConfigDataEnvironmentPostProcessor 之后，才能读到 application*.yml 中的 spring.data.redis.*；
		// 且紧跟 JetCacheDevFallbackEnvironmentPostProcessor 之后，看到 mock 时跳过合成。
		int configDataOrder = ConfigDataEnvironmentPostProcessor.ORDER;
		Integer devFallbackOrder = OrderUtils.getOrder(JetCacheDevFallbackEnvironmentPostProcessor.class);
		Integer uriOrder = OrderUtils.getOrder(JetCacheRedisUriEnvironmentPostProcessor.class);

		assertThat(devFallbackOrder).isNotNull().isGreaterThan(configDataOrder);
		assertThat(uriOrder).isNotNull().isGreaterThan(devFallbackOrder);

		List<Object> ordered = new ArrayList<>(List.of(
			processor,
			new JetCacheDevFallbackEnvironmentPostProcessor(
				LogFactory.getLog(JetCacheDevFallbackEnvironmentPostProcessor.class)),
			(org.springframework.core.Ordered) () -> ConfigDataEnvironmentPostProcessor.ORDER));
		AnnotationAwareOrderComparator.sort(ordered);
		assertThat(ordered.get(1)).isInstanceOf(JetCacheDevFallbackEnvironmentPostProcessor.class);
		assertThat(ordered.get(2)).isInstanceOf(JetCacheRedisUriEnvironmentPostProcessor.class);
	}

	@Test
	void synthesizesUriFromMugsunRedisEnvVars() {
		// 仅通过 MUGSUN_REDIS_* 环境变量配置（未配 spring.data.redis.* 与 REDIS_*）时必须正确合成含口令 URI
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"MUGSUN_REDIS_HOST", "cache.dev.local",
			"MUGSUN_REDIS_PORT", "16379",
			"MUGSUN_REDIS_PASSWORD", "m@g/s%un",
			"MUGSUN_REDIS_DATABASE", "3",
			"jetcache.remote.default.type", "redis.lettuce"));
		processor.postProcessEnvironment(env, null);
		String uri = env.getProperty("jetcache.remote.default.uri");
		assertThat(uri).isEqualTo("redis://:m%40g%2Fs%25un@cache.dev.local:16379/3");
		JetCacheRedisUri.assertRoundTrip(uri, "cache.dev.local", 16379, "m@g/s%un", 3);
	}

	@Test
	void mugsunRedisPasswordAndDatabaseTakePrecedenceOverLegacyRedisEnv() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"MUGSUN_REDIS_HOST", "mugsun-host",
			"REDIS_HOST", "legacy-host",
			"MUGSUN_REDIS_PORT", "6380",
			"REDIS_PORT", "6381",
			"MUGSUN_REDIS_PASSWORD", "mugsun@pw",
			"REDIS_PASSWORD", "legacy@pw",
			"MUGSUN_REDIS_DATABASE", "3",
			"REDIS_DB", "7",
			"jetcache.remote.default.type", "redis.lettuce"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri"))
			.isEqualTo("redis://:mugsun%40pw@mugsun-host:6380/3");
	}

	@Test
	void legacyRedisPasswordAndDbRemainCompatibleWhenMugsunEnvAbsent() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"REDIS_HOST", "legacy-host",
			"REDIS_PORT", "6381",
			"REDIS_PASSWORD", "legacy#pw",
			"REDIS_DB", "6",
			"jetcache.remote.default.type", "redis.lettuce"));
		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri"))
			.isEqualTo("redis://:legacy%23pw@legacy-host:6381/6");
	}

	@Test
	void failsFastWhenMugsunRedisPasswordSetButHostMissing() {
		StandardEnvironment env = envWithoutSystemSources(Map.of(
			"MUGSUN_REDIS_PASSWORD", "dev-secret@1"));
		assertThatThrownBy(() -> processor.postProcessEnvironment(env, null))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("host")
			.hasMessageNotContaining("dev-secret");
		assertThat(env.getPropertySources().contains(JetCacheRedisUriEnvironmentPostProcessor.SOURCE)).isFalse();
	}

	@Test
	void synthesizesDevYmlWithOnlyMugsunRedisPasswordInSystemEnv() {
		// 复现 dev 场景：application.yml 已由 ConfigData 加载，环境变量仅设 MUGSUN_REDIS_PASSWORD
		StandardEnvironment env = new StandardEnvironment();
		env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
			new MapPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
				Map.of("MUGSUN_REDIS_PASSWORD", "dev@pw/1")));
		env.getPropertySources().addLast(new MapPropertySource("applicationConfig", Map.of(
			"spring.data.redis.host", "${MUGSUN_REDIS_HOST:localhost}",
			"spring.data.redis.port", "${MUGSUN_REDIS_PORT:6379}",
			"spring.data.redis.password", "${MUGSUN_REDIS_PASSWORD:}",
			"spring.data.redis.database", "3",
			"jetcache.remote.default.type", "redis.lettuce",
			"jetcache.remote.default.uri", "redis://${MUGSUN_REDIS_HOST:localhost}:${MUGSUN_REDIS_PORT:6379}/3")));

		processor.postProcessEnvironment(env, null);
		assertThat(env.getProperty("jetcache.remote.default.uri"))
			.isEqualTo("redis://:dev%40pw%2F1@localhost:6379/3");
	}
}
