package com.mugsun.core.test;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 容器工具冒烟：只验纯函数与环境契约（惰性启动保证本测试不拉起 Docker）。
 */
class MugsunTestContainersTest {

	@Test
	void externalServicesDefaultsToOff() {
		// CI 未设 MUGSUN_TEST_USE_SERVICES 时必须走容器模式，避免误连本机 5432/6379 开发环境
		assertThat(MugsunTestContainers.useExternalServices()).isFalse();
	}

	@Test
	void envOrFallsBackOnMissingOrBlank() {
		assertThat(MugsunTestContainers.envOr("MUGSUN_STARTER_TEST_NO_SUCH_ENV", "mugsun"))
				.isEqualTo("mugsun");
	}

	@Test
	void containerImagesMatchBootBaseline() {
		assertThat(MugsunTestContainers.POSTGRES_IMAGE).isEqualTo("postgres:16-alpine");
		assertThat(MugsunTestContainers.REDIS_IMAGE).isEqualTo("redis:7-alpine");
		assertThat(MugsunTestContainers.REDIS_PORT).isEqualTo(6379);
	}

	@Test
	void replaceDatabaseSwapsLastPathSegmentOnly() {
		assertThat(MugsunTestContainers.replaceDatabase(
				"jdbc:postgresql://127.0.0.1:32768/mugsun", "mugsun_track"))
				.isEqualTo("jdbc:postgresql://127.0.0.1:32768/mugsun_track");
	}

	@Test
	void replaceDatabaseRejectsInjectedDbName() {
		assertThatThrownBy(() -> MugsunTestContainers.replaceDatabase(
				"jdbc:postgresql://127.0.0.1:32768/mugsun", "x'; DROP TABLE t; --"))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void propertyKeysMatchBootRegistration() {
		assertThat(MugsunTestContainers.PRIMARY_URL_KEY)
				.isEqualTo("mybatis-flex.datasource.primary.url");
		assertThat(MugsunTestContainers.REDIS_HOST_KEY).isEqualTo("spring.data.redis.host");
		assertThat(MugsunTestContainers.JETCACHE_URI_KEY).isEqualTo("jetcache.remote.default.uri");
	}
}
