package com.mugsun.core.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 缓存 starter 自有配置（前缀 {@code mugsun.cache}）。
 *
 * <p>本 starter 消费两组配置，职责不要混：
 * <ul>
 *   <li>本类一组（{@code mugsun.cache.*}）：控制「本 starter 的后处理器与编解码 Bean 要不要装、URI 合成兜底值、开发兜底模式」，
 *       在应用启动极早期（{@code EnvironmentPostProcessor} 阶段）以原始环境值读取——此时
 *       {@code @ConfigurationProperties} 还没绑定，所以下面每项也同时是环境变量可直读的键名（如 {@code mugsun.cache.enabled=false}
 *       写在命令行 {@code --mugsun.cache.enabled=false} 或环境变量 {@code MUGSUN_CACHE_ENABLED=false} 都生效）；</li>
 *   <li>上游 JetCache 一组（{@code jetcache.*}）：{@code jetcache.remote.default.type/uri/valueEncoder/valueDecoder/broadcastChannel} 等，
 *       由 JetCache 自己的自动配置消费，本类不重复绑定。推荐 yml 片段见 {@link MugsunCacheAutoConfiguration} 类注释。</li>
 * </ul>
 *
 * <p>Redis 连接本身的分字段配置仍只有一份真源：{@code spring.data.redis.host/port/password/database}
 * （可再由 {@code MUGSUN_REDIS_HOST/REDIS_HOST}、{@code MUGSUN_REDIS_PASSWORD/REDIS_PASSWORD}、
 * {@code MUGSUN_REDIS_PORT/REDIS_PORT}、{@code MUGSUN_REDIS_DATABASE/REDIS_DB}
 * 环境变量兜底，优先级链见 {@link JetCacheRedisUriEnvironmentPostProcessor} 类注释）。JetCache 的
 * {@code jetcache.remote.default.uri} 由本 starter 在启动时合成，应用不要手拼含口令的 uri。
 */
@ConfigurationProperties(prefix = "mugsun.cache")
public class MugsunCacheProperties {

	/**
	 * 总开关，默认 {@code true}。
	 * <p>{@code false} 时：① 自动配置不注册 {@code jsonValueEncoder/jsonValueDecoder} Bean；
	 * ② 两个环境后处理器全部跳过（不合成 uri、不回解析核对、不做开发 mock 兜底）。
	 * 注意这只关本 starter 的件：JetCache 上游自动配置靠 classpath 上的
	 * {@code jetcache-autoconfigure} 生效，完全不用 JetCache 的应用不要引入本 starter。
	 */
	private boolean enabled = true;

	/**
	 * 是否由 {@code spring.data.redis} 分字段合成 {@code jetcache.remote.default.uri} 并回解析核对，默认 {@code true}。
	 * <p>{@code false} 时后处理器不合成、也不核对，yml 里显式写的 uri 原样生效——口令含 {@code @ : / ? # %} 时
	 * 必须自行百分号编码，否则 Lettuce 会错误解析 host/db 且只在运行时暴露。除非有明确理由（例如 uri 已托管在配置中心且确认已编码），不要关闭。
	 */
	private boolean uriSynthesisEnabled = true;

	/**
	 * 合成 uri 时 Redis 端口的兜底值，默认 {@code 6379}。
	 * 优先级：{@code spring.data.redis.port} &gt; {@code MUGSUN_REDIS_PORT} &gt; {@code REDIS_PORT} &gt; 本项。
	 */
	private int defaultRedisPort = 6379;

	/**
	 * 合成 uri 时 Redis 库号（database）的兜底值，默认 {@code 0}。
	 * 优先级：{@code spring.data.redis.database} &gt; {@code MUGSUN_REDIS_DATABASE} &gt; {@code REDIS_DB} &gt; 本项。
	 * 注意多应用共用一个 Redis 时用库号隔离（如 JetCache 用 3、业务用 0），不要靠猜——yml 里显式写
	 * {@code spring.data.redis.database} 后本兜底基本用不上。
	 */
	private int defaultRedisDatabase = 0;

	/**
	 * 非生产环境缺 Redis 时把 JetCache remote 切到进程内 {@code mock} 的行为，默认 {@code auto}。
	 * 取值（大小写不敏感）：
	 * <ul>
	 *   <li>{@code auto}：非生产 profile（dev/test/local）且探测不到 Redis（200ms socket 连接）才切 mock；</li>
	 *   <li>{@code mock}：非生产时强制切 mock、不探测（alias：{@code fallback/local/memory}，与别名键 {@code mugsun.redis.mode} 同义）；</li>
	 *   <li>{@code never}：从不兜底，缺 Redis 就在启动或首用时失败（alias：{@code redis/required}，与别名键 {@code mugsun.redis.mode} 同义）。</li>
	 * </ul>
	 * 生产判定 fail-closed：无 active profile、或含 prod/production/prd/staging、或不含任何非生产 profile，都按生产对待，
	 * 生产环境下 {@code mock} 只打 WARN 并忽略。同时兼容别名键 {@code mugsun.redis.mode}（主配置键优先）。
	 * 本 starter 的兜底仅作用于 {@code jetcache.remote.default.type=mock}；验证码、会话、分布式锁等组件的进程内兜底由各自模块管理。
	 */
	private String devFallbackMode = "auto";

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isUriSynthesisEnabled() {
		return uriSynthesisEnabled;
	}

	public void setUriSynthesisEnabled(boolean uriSynthesisEnabled) {
		this.uriSynthesisEnabled = uriSynthesisEnabled;
	}

	public int getDefaultRedisPort() {
		return defaultRedisPort;
	}

	public void setDefaultRedisPort(int defaultRedisPort) {
		this.defaultRedisPort = defaultRedisPort;
	}

	public int getDefaultRedisDatabase() {
		return defaultRedisDatabase;
	}

	public void setDefaultRedisDatabase(int defaultRedisDatabase) {
		this.defaultRedisDatabase = defaultRedisDatabase;
	}

	public String getDevFallbackMode() {
		return devFallbackMode;
	}

	public void setDevFallbackMode(String devFallbackMode) {
		this.devFallbackMode = devFallbackMode == null ? "auto" : devFallbackMode;
	}
}
