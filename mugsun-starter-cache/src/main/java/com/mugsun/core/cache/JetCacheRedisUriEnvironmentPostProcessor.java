package com.mugsun.core.cache;

import org.apache.commons.logging.Log;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.PlaceholderResolutionException;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用 {@code spring.data.redis} 分字段合成 JetCache remote uri（口令百分号编码），启动时回解析核对。
 *
 * <p>这就是「多环境 Redis URI 合成坑」的收敛点：dev/test/prod 的 host 与口令来源各不相同
 * （yml 占位、环境变量、命令行），但 JetCache 只认整串 uri。本后处理器在自动配置之前跑，
 * 按下表优先级把各环境来源收敛成一条已核对的 {@code jetcache.remote.default.uri}：
 * <table>
 *   <caption>JetCache Redis URI 分量优先级</caption>
 *   <tr><th>分量</th><th>优先级（从高到低）</th></tr>
 *   <tr><td>host</td><td>{@code spring.data.redis.host} → {@code MUGSUN_REDIS_HOST} → {@code REDIS_HOST}</td></tr>
 *   <tr><td>password</td><td>{@code spring.data.redis.password} → {@code MUGSUN_REDIS_PASSWORD}
 *       → {@code REDIS_PASSWORD}（空白视为无口令）</td></tr>
 *   <tr><td>port</td><td>{@code spring.data.redis.port} → {@code MUGSUN_REDIS_PORT} → {@code REDIS_PORT}
 *       → {@code mugsun.cache.default-redis-port}（默认 6379）</td></tr>
 *   <tr><td>database</td><td>{@code spring.data.redis.database} → {@code MUGSUN_REDIS_DATABASE}
 *       → {@code REDIS_DB} → {@code mugsun.cache.default-redis-database}（默认 0）</td></tr>
 * </table>
 *
 * <p>合成的属性源插在 {@code systemEnvironment} 之后：覆盖 application-*.yml 里可能存在的裸拼口令 uri，
 * 但不压过命令行 / 系统属性 / 环境变量里显式的 {@code jetcache.remote.default.uri} 这样的高优先级来源；
 * 显式 uri 也不豁免——最终生效的 uri 一律按 {@code spring.data.redis} 同口径回解析核对
 * （{@link JetCacheRedisUri#assertRoundTrip}），不一致拒绝启动，避免未编码口令或连错库静默生效。
 * {@code jetcache.remote.default.type=mock}（开发兜底，见 {@link JetCacheDevFallbackEnvironmentPostProcessor}）时整段跳过。
 *
 * <p>失败语义（全部 fail-fast，不静默降级）：口令占位符未解析 → 拒（禁止按空口令连）；
 * host 缺失/占位未解析但口令非空 → 拒（禁止落到 JetCache 默认无口令 uri）；
 * host 缺失且口令为空 → 跳过合成（本地/测试空口令场景常见，不报错刷屏）；
 * port/database 非法 → 拒。{@code mugsun.cache.enabled=false} 或 {@code mugsun.cache.uri-synthesis-enabled=false}
 * 时整段跳过（含核对），后者风险见 {@link MugsunCacheProperties}。
 *
 * <p>排序：{@code @Order(ConfigDataEnvironmentPostProcessor.ORDER + 2)}，位于 {@link ConfigDataEnvironmentPostProcessor}
 * 与开发兜底后处理器之后——既能读取 {@code application*.yml} 里的 {@code spring.data.redis.*}，
 * 也能在兜底已把 type 切成 mock 时及时跳过，两者的相对顺序是语义的一部分，不要调换。
 */
@Order(ConfigDataEnvironmentPostProcessor.ORDER + 2)
public class JetCacheRedisUriEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String SOURCE = "mugsunJetCacheRedisUri";
	static final String URI_KEY = "jetcache.remote.default.uri";
	static final String TYPE_KEY = "jetcache.remote.default.type";

	private final Log log;

	public JetCacheRedisUriEnvironmentPostProcessor(DeferredLogFactory logFactory) {
		this.log = logFactory.getLog(JetCacheRedisUriEnvironmentPostProcessor.class);
	}

	/** 单测用：包可见——SpringFactoriesLoader 要求恰好一个 public 构造器（DeferredLogFactory），多一个 public 会实例化失败。 */
	JetCacheRedisUriEnvironmentPostProcessor(Log log) {
		this.log = log;
	}

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
		if (!boolValue(env, "mugsun.cache.enabled", true)
			|| !boolValue(env, "mugsun.cache.uri-synthesis-enabled", true)) {
			return;
		}
		String type = optional(env, TYPE_KEY, "redis.lettuce").trim();
		if ("mock".equalsIgnoreCase(type)) {
			return;
		}

		Resolved host = firstResolved(env,
			"spring.data.redis.host", "MUGSUN_REDIS_HOST", "REDIS_HOST");
		Resolved password = firstResolved(env,
			"spring.data.redis.password", "MUGSUN_REDIS_PASSWORD", "REDIS_PASSWORD");

		// 口令占位未解析 → 禁止当空口令合成无 AUTH URI（连上去也是连错：无口令库八成不存在或不是目标库）
		if (password.unresolved) {
			throw new IllegalStateException(
				"Redis 口令占位符未解析（spring.data.redis.password / MUGSUN_REDIS_PASSWORD / REDIS_PASSWORD），"
					+ "已拒绝合成 jetcache uri（禁止按空口令降级）");
		}

		String passwordValue = normalizePassword(password.value);
		boolean hasPassword = StringUtils.hasText(passwordValue);

		if (!host.hasText()) {
			if (hasPassword) {
				// 口令已在却连 host 都没有：放行只会落到 JetCache 默认 uri（无口令 localhost）静默连错，必须拒
				throw new IllegalStateException(
					"Redis host 未配置或占位符未解析，但口令非空，已拒绝启动"
						+ "（禁止 JetCache 静默落到无口令默认 uri）");
			}
			// 无 host 且无口令：本地空口令场景，跳过合成、不覆盖任何来源已有的 uri
			log.debug("跳过 jetcache uri 合成：Redis host 未配置或占位未解析，且口令为空");
			return;
		}

		int port = parsePort(firstNonBlank(
			optional(env, "spring.data.redis.port"),
			optional(env, "MUGSUN_REDIS_PORT"),
			optional(env, "REDIS_PORT"),
			optional(env, "mugsun.cache.default-redis-port"),
			"6379"));
		int database = parseDatabase(firstNonBlank(
			optional(env, "spring.data.redis.database"),
			optional(env, "MUGSUN_REDIS_DATABASE"),
			optional(env, "REDIS_DB"),
			optional(env, "mugsun.cache.default-redis-database"),
			"0"));

		String uri = JetCacheRedisUri.build(host.value.trim(), port, passwordValue, database);

		Map<String, Object> map = new LinkedHashMap<>();
		map.put(URI_KEY, uri);
		insertBelowSystemSources(env.getPropertySources(), new MapPropertySource(SOURCE, map));

		// 显式 uri（命令行/系统属性/环境变量）优先级高于本 SOURCE、不会被覆盖；
		// 对最终生效 uri 按 spring.data.redis 同口径回解析核对，堵住未编码口令旁路
		String effective = env.getProperty(URI_KEY);
		if (!StringUtils.hasText(effective)) {
			throw new IllegalStateException("jetcache.remote.default.uri 为空，已拒绝启动");
		}
		JetCacheRedisUri.assertRoundTrip(effective, host.value.trim(), port, passwordValue, database);
		if (!uri.equals(effective)) {
			log.debug("保留显式 jetcache.remote.default.uri，已与 spring.data.redis 回解析核对");
		} else if (hasPassword) {
			log.debug("已按 spring.data.redis 合成 jetcache uri（口令已 URL 编码，长度="
				+ passwordValue.length() + "）");
		}
	}

	static void insertBelowSystemSources(MutablePropertySources sources, MapPropertySource ps) {
		if (sources.contains(SOURCE)) {
			sources.replace(SOURCE, ps);
			return;
		}
		if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
			sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, ps);
		} else if (sources.contains(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)) {
			sources.addAfter(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, ps);
		} else {
			sources.addFirst(ps);
		}
	}

	/** 单键解析：区分缺省、有值、占位未解析（占位未解析时 getProperty 抛 PlaceholderResolutionException）。 */
	static Resolved resolve(ConfigurableEnvironment env, String key) {
		try {
			return new Resolved(env.getProperty(key), false);
		} catch (PlaceholderResolutionException e) {
			return Resolved.UNRESOLVED;
		}
	}

	/**
	 * 按优先级取第一个有文本的值；途中遇到占位未解析且后面再没有有文本值时，整体视为 unresolved
	 * （上层据此决定「跳过」还是「拒绝启动」，不能把未解析占位当成没配）。
	 */
	static Resolved firstResolved(ConfigurableEnvironment env, String... keys) {
		boolean sawUnresolved = false;
		if (keys == null) {
			return Resolved.ABSENT;
		}
		for (String key : keys) {
			Resolved r = resolve(env, key);
			if (r.unresolved) {
				sawUnresolved = true;
				continue;
			}
			if (StringUtils.hasText(r.value)) {
				return r;
			}
		}
		return sawUnresolved ? Resolved.UNRESOLVED : Resolved.ABSENT;
	}

	/** 占位符无法解析时视为未配置（返回 null），不抛——给 port/database 这类「有兜底值」的项用。 */
	static String optional(ConfigurableEnvironment env, String key) {
		return resolve(env, key).value;
	}

	static String optional(ConfigurableEnvironment env, String key, String defaultValue) {
		String v = optional(env, key);
		return v != null ? v : defaultValue;
	}

	/** 读本 starter 的布尔开关：显式 {@code false} 才关；占位未解析或写错值回默认（宁可合成核对，不因笔误静默跳过安全检查）。 */
	static boolean boolValue(ConfigurableEnvironment env, String key, boolean defaultValue) {
		String v = optional(env, key);
		if (v == null) {
			return defaultValue;
		}
		return !"false".equalsIgnoreCase(v.trim());
	}

	/** null / 空白 → ""；有意义的口令原样保留（不 trim 内部空格，仅整体空白时清空）。 */
	static String normalizePassword(String raw) {
		if (raw == null || raw.isBlank()) {
			return "";
		}
		return raw;
	}

	private static String firstNonBlank(String... values) {
		if (values == null) {
			return null;
		}
		for (String v : values) {
			if (StringUtils.hasText(v)) {
				return v;
			}
		}
		return null;
	}

	private static int parsePort(String raw) {
		try {
			int p = Integer.parseInt(raw.trim());
			if (p < 1 || p > 65535) {
				throw new IllegalStateException("Redis port 非法: " + raw);
			}
			return p;
		} catch (NumberFormatException e) {
			throw new IllegalStateException("Redis port 非法: " + raw, e);
		}
	}

	private static int parseDatabase(String raw) {
		try {
			int db = Integer.parseInt(raw.trim());
			if (db < 0) {
				throw new IllegalStateException("Redis database 非法: " + raw);
			}
			return db;
		} catch (NumberFormatException e) {
			throw new IllegalStateException("Redis database 非法: " + raw, e);
		}
	}

	/** 属性解析结果：value 可为 null；unresolved 表示占位未解析（与「没配」是两回事）。 */
	static final class Resolved {
		static final Resolved ABSENT = new Resolved(null, false);
		static final Resolved UNRESOLVED = new Resolved(null, true);

		final String value;
		final boolean unresolved;

		Resolved(String value, boolean unresolved) {
			this.value = value;
			this.unresolved = unresolved;
		}

		boolean hasText() {
			return StringUtils.hasText(value);
		}
	}
}
