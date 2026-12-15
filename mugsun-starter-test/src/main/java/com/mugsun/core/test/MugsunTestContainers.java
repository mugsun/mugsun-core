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
 * 集成测试容器基座：PostgreSQL 16 / Redis 7 单例容器（JVM 级复用）+ CI 外部服务切换。
 *
 * <p>泛化自 mugsun-boot 的 {@code AbstractIntegrationTest}（boot 现行实现）：
 * 容器镜像、环境变量契约（{@code MUGSUN_TEST_USE_SERVICES} 与 {@code POSTGRES_*}/{@code REDIS_*}）、
 * 动态属性注册键名、{@code ensureExtraDatabase} 幂等建库均保持一致；
 * boot 特化项（埋点库 track 数据源、sys_user 播种、SM2 登录链路、产品属性覆写）不在本类，
 * 附加数据源由子类用 {@link #jdbcUrlForDatabase(String)} 在自己的
 * {@code @DynamicPropertySource} 中注册。
 *
 * <p>与 boot 基座的差异：容器改为惰性启动（{@link #ensureStarted()} 首次调用时 start），
 * 类初始化不拉起 Docker——纯单元冒烟测试引用本类做环境变量/URL 纯函数验证时不触发容器。
 * 数据全部落在容器随机端口，绝不触达本机 5432/6379 的开发环境。
 */
public final class MugsunTestContainers {

	/** PostgreSQL 容器镜像（与 boot 基座一致） */
	static final String POSTGRES_IMAGE = "postgres:16-alpine";
	/** Redis 容器镜像（与 boot 基座一致） */
	static final String REDIS_IMAGE = "redis:7-alpine";
	/** Redis 容器内端口（与 boot 基座一致） */
	static final int REDIS_PORT = 6379;

	/** 主数据源 URL 属性键（Flex 约定，与 boot 基座一致；子类可用属性覆写表改值不要改键） */
	public static final String PRIMARY_URL_KEY = "mybatis-flex.datasource.primary.url";
	/** 主数据源用户名属性键 */
	public static final String PRIMARY_USERNAME_KEY = "mybatis-flex.datasource.primary.username";
	/** 主数据源密码属性键 */
	public static final String PRIMARY_PASSWORD_KEY = "mybatis-flex.datasource.primary.password";
	/** Spring Data Redis 主机属性键 */
	public static final String REDIS_HOST_KEY = "spring.data.redis.host";
	/** Spring Data Redis 端口属性键 */
	public static final String REDIS_PORT_KEY = "spring.data.redis.port";
	/** JetCache 远程缓存 URI 属性键（/3 与 boot 基座一致） */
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
	 * 注册主数据源 + Redis + JetCache 动态属性（键名/取值与 boot 基座一致）。
	 * 产品特化属性（本地文件存储、关闭后台任务、健康检查开关等）由子类经属性覆写表追加，不在本类。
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

	/** Testcontainers 主库 JDBC（租户独立数据源等联调用；泛化自 boot 基座同名方法） */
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

	/** 将 JDBC URL 的库名段替换为指定库（纯函数；泛化自 boot 基座的 trackJdbcUrl/jdbcUrlForDatabase） */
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
	 * 在同容器/同外部 PG 上创建附加库（幂等判重）。用于租户独立数据源联调，不污染主库 schema。
	 * 泛化自 boot 基座 {@code ensureExtraDatabase}；库名经白名单校验后才拼入 DDL。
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
