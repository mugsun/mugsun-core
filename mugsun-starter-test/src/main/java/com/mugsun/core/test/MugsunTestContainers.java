package com.mugsun.core.test;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 集成测试容器基座：PostgreSQL 16 / Redis 7 惰性单例容器（JVM 级复用）+ CI 外部服务切换。
 *
 * <p>支持通过 {@code MUGSUN_TEST_USE_SERVICES} 与 {@code POSTGRES_*}/{@code REDIS_*} 环境变量切换至
 * 外部服务，提供动态属性注册与 {@link #ensureExtraDatabase(String)} 幂等附加库创建；附加数据源由子类经
 * {@link #jdbcUrlForDatabase(String)} 在自身的 {@code @DynamicPropertySource} 中按需注册。
 *
 * <p>容器采用惰性启动（首次调用 {@link #ensureStarted()} 时启动），类初始化阶段不拉起 Docker；
 * 数据均落在容器随机端口，不触达本机默认 5432/6379 开发端口。
 */
public final class MugsunTestContainers {

	/** PostgreSQL 容器镜像 */
	static final String POSTGRES_IMAGE = "postgres:16-alpine";
	/** Redis 容器镜像 */
	static final String REDIS_IMAGE = "redis:7-alpine";
	/** Redis 容器内端口 */
	static final int REDIS_PORT = 6379;

	/** 主数据源 URL 属性键（MyBatis-Flex 约定；子类可通过属性覆写表覆盖值） */
	public static final String PRIMARY_URL_KEY = "mybatis-flex.datasource.primary.url";
	/** 主数据源用户名属性键 */
	public static final String PRIMARY_USERNAME_KEY = "mybatis-flex.datasource.primary.username";
	/** 主数据源密码属性键 */
	public static final String PRIMARY_PASSWORD_KEY = "mybatis-flex.datasource.primary.password";
	/** Spring Data Redis 主机属性键 */
	public static final String REDIS_HOST_KEY = "spring.data.redis.host";
	/** Spring Data Redis 端口属性键 */
	public static final String REDIS_PORT_KEY = "spring.data.redis.port";
	/** JetCache 远程缓存 URI 属性键（默认使用库号 /3） */
	public static final String JETCACHE_URI_KEY = "jetcache.remote.default.uri";

	/** 库名白名单：附加库名只允许字母/数字/下划线，杜绝拼 SQL 注入面 */
	private static final Pattern DB_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_]+");

	/** CI 可通过环境变量切换到外部服务（GitHub Actions services: Postgres/Redis） */
	static boolean useExternalServices() {
		String flag = System.getenv("MUGSUN_TEST_USE_SERVICES");
		return flag != null && ("true".equalsIgnoreCase(flag) || "1".equals(flag));
	}

	static String envOr(String key, String def) {
		String v = System.getenv(key);
		return v == null || v.isBlank() ? def : v;
	}

	private static final String EXT_PG_HOST = envOr("POSTGRES_HOST", "127.0.0.1");
	private static final int EXT_PG_PORT = Integer.parseInt(envOr("POSTGRES_PORT", "5432"));
	private static final String EXT_PG_DB = envOr("POSTGRES_DB", "mugsun");
	private static final String EXT_PG_USER = envOr("POSTGRES_USER", "mugsun");
	private static final String EXT_PG_PASS = envOr("POSTGRES_PASSWORD", "mugsun");
	private static final String EXT_REDIS_HOST = envOr("REDIS_HOST", "127.0.0.1");
	private static final int EXT_REDIS_PORT = Integer.parseInt(envOr("REDIS_PORT", "6379"));

	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse(POSTGRES_IMAGE))
			.withDatabaseName("mugsun")
			.withUsername("mugsun")
			.withPassword("mugsun");

	private static final GenericContainer<?> REDIS = new GenericContainer<>(
			DockerImageName.parse(REDIS_IMAGE))
			.withExposedPorts(REDIS_PORT);

	private static volatile boolean started;

	private MugsunTestContainers() {
	}

	/** 惰性启动单例容器（外部服务模式为无操作）；多次调用幂等 */
	public static synchronized void ensureStarted() {
		if (started || useExternalServices()) {
			return;
		}
		POSTGRES.start();
		REDIS.start();
		started = true;
	}

	/** 容器模式下两个容器都已在跑（外部服务模式恒为 true，调用方无需区分） */
	public static boolean containersRunning() {
		return useExternalServices() || (POSTGRES.isRunning() && REDIS.isRunning());
	}

	/**
	 * 注册主数据源 + Redis + JetCache 动态属性。
	 * 应用特化属性由子类经属性覆写表按需追加。
	 */
	public static void registerProperties(DynamicPropertyRegistry registry) {
		ensureStarted();
		if (useExternalServices()) {
			registry.add(PRIMARY_URL_KEY,
					() -> "jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/" + EXT_PG_DB);
			registry.add(PRIMARY_USERNAME_KEY, () -> EXT_PG_USER);
			registry.add(PRIMARY_PASSWORD_KEY, () -> EXT_PG_PASS);
		} else {
			registry.add(PRIMARY_URL_KEY, POSTGRES::getJdbcUrl);
			registry.add(PRIMARY_USERNAME_KEY, POSTGRES::getUsername);
			registry.add(PRIMARY_PASSWORD_KEY, POSTGRES::getPassword);
		}
		if (useExternalServices()) {
			registry.add(REDIS_HOST_KEY, () -> EXT_REDIS_HOST);
			registry.add(REDIS_PORT_KEY, () -> EXT_REDIS_PORT);
		} else {
			registry.add(REDIS_HOST_KEY, REDIS::getHost);
			registry.add(REDIS_PORT_KEY, () -> REDIS.getMappedPort(REDIS_PORT));
		}
		registry.add(JETCACHE_URI_KEY,
				() -> "redis://" + redisHost() + ":" + redisPort() + "/3");
	}

	/** 返回主库 JDBC URL（容器/外部服务双模式） */
	public static String primaryJdbcUrl() {
		ensureStarted();
		return useExternalServices()
				? "jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/" + EXT_PG_DB
				: POSTGRES.getJdbcUrl();
	}

	public static String primaryJdbcUsername() {
		ensureStarted();
		return useExternalServices() ? EXT_PG_USER : POSTGRES.getUsername();
	}

	public static String primaryJdbcPassword() {
		ensureStarted();
		return useExternalServices() ? EXT_PG_PASS : POSTGRES.getPassword();
	}

	public static String redisHost() {
		ensureStarted();
		return useExternalServices() ? EXT_REDIS_HOST : REDIS.getHost();
	}

	public static int redisPort() {
		ensureStarted();
		return useExternalServices() ? EXT_REDIS_PORT : REDIS.getMappedPort(REDIS_PORT);
	}

	/** 将 JDBC URL 的库名段替换为指定库 */
	static String replaceDatabase(String jdbcUrl, String databaseName) {
		if (databaseName == null || !DB_NAME_PATTERN.matcher(databaseName).matches()) {
			throw new IllegalArgumentException("非法库名：" + databaseName);
		}
		return jdbcUrl.substring(0, jdbcUrl.lastIndexOf('/')) + "/" + databaseName;
	}

	/** 将主库 JDBC URL 的库名段替换为指定库（容器/外部双模式） */
	public static String jdbcUrlForDatabase(String databaseName) {
		return replaceDatabase(primaryJdbcUrl(), databaseName);
	}

	/**
	 * 在同容器/同外部 PostgreSQL 上幂等创建附加库，用于多数据源联调且不污染主库 schema；
	 * 库名经白名单校验后拼入 DDL。
	 */
	public static void ensureExtraDatabase(String databaseName) {
		if (databaseName == null || !DB_NAME_PATTERN.matcher(databaseName).matches()) {
			throw new IllegalArgumentException("非法库名：" + databaseName);
		}
		ensureStarted();
		String adminUrl = useExternalServices()
				? ("jdbc:postgresql://" + EXT_PG_HOST + ":" + EXT_PG_PORT + "/postgres")
				: replaceDatabase(POSTGRES.getJdbcUrl(), "postgres");
		try (Connection c = DriverManager.getConnection(
				adminUrl, primaryJdbcUsername(), primaryJdbcPassword());
			 Statement st = c.createStatement();
			 ResultSet rs = st.executeQuery(
					 "SELECT 1 FROM pg_database WHERE datname = '" + databaseName + "'")) {
			if (!rs.next()) {
				st.execute("CREATE DATABASE " + databaseName);
			}
		} catch (Exception e) {
			throw new IllegalStateException("创建附加库失败：" + databaseName, e);
		}
	}

	/** 供基座类在 {@code @DynamicPropertySource} 末尾统一追加子类的属性覆写表 */
	static void registerOverrides(DynamicPropertyRegistry registry,
			java.util.Map<String, Supplier<Object>> overrides) {
		overrides.forEach(registry::add);
	}
}
