package com.mugsun.core.cache;

import org.apache.commons.logging.Log;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.PlaceholderResolutionException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 开发态缺 Redis 时的 JetCache 兜底：非生产（dev/test/local）且探测不到 Redis 时，
 * 把 {@code jetcache.remote.default.type} 切到进程内 {@code mock} 并打 WARN，
 * 让本地开发不用先起 Redis 也能跑；生产环境永不兜底，缺 Redis 该在启动/首用时失败。
 *
 * <p>模式（优先读取 {@code mugsun.cache.dev-fallback-mode}，兼容别名键 {@code mugsun.redis.mode}）：
 * <ul>
 *   <li>{@code auto}（默认）：非生产且探测不到 Redis 才切 mock，探测超时 200ms；</li>
 *   <li>{@code mock}（alias {@code fallback/local/memory}）：非生产强制切 mock、不探测；生产下只 WARN 并忽略；</li>
 *   <li>{@code never}（alias {@code redis/required}）：从不兜底。</li>
 * </ul>
 * {@code mugsun.cache.enabled=false} 时整段跳过。本处理器仅负责 JetCache remote 兜底；
 * 验证码、会话、分布式锁等组件的进程内兜底由各自模块独立管理，避免缓存模块反向耦合业务属性。
 *
 * <p>排序 {@code @Order(ConfigDataEnvironmentPostProcessor.ORDER + 1)}：紧跟 {@link ConfigDataEnvironmentPostProcessor}
 * 之后（确保已加载 {@code application*.yml} 与 active profiles），且必须跑在 {@link JetCacheRedisUriEnvironmentPostProcessor} 之前，
 * 先把 type 切成 mock、后者看到 mock 后跳过 uri 合成；顺序反过来会先合成一个连不上的 uri 再兜底，行为不一致。
 *
 * <p>探测地址口径与 uri 合成一致：host 取 {@code spring.data.redis.host} → {@code MUGSUN_REDIS_HOST} →
 * {@code REDIS_HOST} → {@code localhost}；port 取 {@code spring.data.redis.port} → {@code MUGSUN_REDIS_PORT} →
 * {@code REDIS_PORT} → {@code mugsun.cache.default-redis-port}（默认 6379）。占位未解析按「探测不到」处理（非生产下切 mock）。
 */
@Order(ConfigDataEnvironmentPostProcessor.ORDER + 1)
public class JetCacheDevFallbackEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String SOURCE = "mugsunJetCacheDevFallback";
	static final String APPLIED_KEY = "mugsun.cache.redis-dev-fallback-applied";
	private static final int PROBE_TIMEOUT_MS = 200;

	/** 非生产 profile 白名单（trim + 小写后匹配）。 */
	private static final Set<String> NON_PRODUCTION = Set.of("dev", "test", "local");
	/** 只要出现其中之一就按生产处理（即使同时带 dev）。 */
	private static final Set<String> PRODUCTION_VETO = Set.of("prod", "production", "prd", "staging");

	private final Log log;

	public JetCacheDevFallbackEnvironmentPostProcessor(DeferredLogFactory logFactory) {
		this.log = logFactory.getLog(JetCacheDevFallbackEnvironmentPostProcessor.class);
	}

	/** 单测用：包可见，理由同 {@link JetCacheRedisUriEnvironmentPostProcessor} 的包可见构造器。 */
	JetCacheDevFallbackEnvironmentPostProcessor(Log log) {
		this.log = log;
	}

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
		if (!JetCacheRedisUriEnvironmentPostProcessor.boolValue(env, "mugsun.cache.enabled", true)) {
			return;
		}
		String mode = resolveMode(env);
		if ("never".equals(mode)) {
			return;
		}
		boolean nonProd = !isProduction(env);
		if (!nonProd) {
			// 强制 mock 只在非生产有效；auto 在生产本来就不触发，这里统一对 mock 形态打 WARN 后返回
			if ("mock".equals(mode)) {
				log.warn("mugsun.cache.dev-fallback-mode=mock 仅非生产有效，生产已忽略");
			}
			return;
		}
		if ("auto".equals(mode) && redisReachable(env)) {
			return;
		}

		Map<String, Object> map = new LinkedHashMap<>();
		map.put("jetcache.remote.default.type", "mock");
		map.put(APPLIED_KEY, "true");
		// 插在 systemEnvironment 之后：覆盖 application.yml 缺省，但不压过命令行 / 系统属性 / 环境变量
		insertBelowSystemSources(env.getPropertySources(), new MapPropertySource(SOURCE, map));

		log.warn("开发态未连上 Redis（" + probeHost(env) + ":" + probePortText(env)
			+ "），JetCache remote 已降级为进程内 mock（mugsun.cache.redis-dev-fallback-applied=true）。"
			+ "生产请提供 Redis；强制真实 Redis 可设 mugsun.cache.dev-fallback-mode=never");
	}

	/** 优先读取 {@code mugsun.cache.dev-fallback-mode}，未配置时回退读取别名键 {@code mugsun.redis.mode}，默认 {@code auto}；别名归一到 auto/mock/never。 */
	static String resolveMode(ConfigurableEnvironment env) {
		String raw = JetCacheRedisUriEnvironmentPostProcessor.optional(env, "mugsun.cache.dev-fallback-mode");
		if (raw == null) {
			raw = JetCacheRedisUriEnvironmentPostProcessor.optional(env, "mugsun.redis.mode");
		}
		if (raw == null) {
			return "auto";
		}
		return switch (raw.trim().toLowerCase(Locale.ROOT)) {
			case "mock", "fallback", "local", "memory" -> "mock";
			case "never", "redis", "required" -> "never";
			default -> "auto";
		};
	}

	/** 是否按生产对待（fail-closed）：无 active profile、或含生产 veto、或不含任何非生产 profile，都算生产。 */
	static boolean isProduction(Environment environment) {
		boolean sawAny = false;
		boolean sawNonProd = false;
		for (String p : environment.getActiveProfiles()) {
			String v = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
			if (v.isEmpty()) {
				continue;
			}
			sawAny = true;
			if (PRODUCTION_VETO.contains(v)) {
				return true;
			}
			if (NON_PRODUCTION.contains(v)) {
				sawNonProd = true;
			}
		}
		return !sawAny || !sawNonProd;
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
			sources.addLast(ps);
		}
	}

	private static String probeHost(ConfigurableEnvironment env) {
		String host = firstText(env, "spring.data.redis.host", "MUGSUN_REDIS_HOST", "REDIS_HOST");
		return host != null ? host : "localhost";
	}

	private static String probePortText(ConfigurableEnvironment env) {
		String port = firstText(env, "spring.data.redis.port", "MUGSUN_REDIS_PORT", "REDIS_PORT",
			"mugsun.cache.default-redis-port");
		return port != null ? port : "6379";
	}

	/** 取第一个有文本的原始值；占位未解析的键跳过（探测场景下 unresolved 只说明没注入，按缺省走）。 */
	private static String firstText(ConfigurableEnvironment env, String... keys) {
		for (String key : keys) {
			String v;
			try {
				v = env.getProperty(key);
			} catch (PlaceholderResolutionException e) {
				continue;
			}
			if (v != null && !v.isBlank()) {
				return v.trim();
			}
		}
		return null;
	}

	static boolean redisReachable(ConfigurableEnvironment env) {
		int port;
		try {
			port = Integer.parseInt(probePortText(env));
		} catch (NumberFormatException e) {
			return false;
		}
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(probeHost(env), port), PROBE_TIMEOUT_MS);
			return true;
		} catch (IOException e) {
			return false;
		}
	}
}
