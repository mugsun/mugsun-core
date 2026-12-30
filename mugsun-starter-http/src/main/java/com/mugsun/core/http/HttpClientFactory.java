package com.mugsun.core.http;

import com.mugsun.core.http.annotation.HttpClient;
import com.mugsun.core.http.config.HttpClientProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 声明式 HTTP 客户端代理工厂：为标注了 {@link HttpClient} 的接口生成代理，
 * 方法上用 Spring 的 {@code @GetExchange}/{@code @PostExchange} 等声明路径与参数，
 * 底层由 {@link HttpServiceProxyFactory} + {@link RestClient} 执行真实调用。
 *
 * <p>每次调用依次经过：重试循环（连接失败/5xx/429 默认只重试静态声明为幂等的方法，采用指数退避加抖动并尊重
 * {@code Retry-After}，见 {@link HttpClientProperties.Retry}）→ 单次尝试舱壁占名额（满了抛
 * {@link BulkheadFullException}，退避等待期间不占用并发信号量）→
 * RestClient 拦截器链（容器里收集的全部 {@code ClientHttpRequestInterceptor} Bean，链路追踪的出站传播
 * 拦截器在其中——见 mugsun-starter-trace 的装配说明）。
 *
 * <p>用法（通常在应用自己的配置类里）：
 * <pre>
 * &#64;Bean
 * UserApi userApi(HttpClientFactory httpClients) { return httpClients.create(UserApi.class); }
 * </pre>
 */
public class HttpClientFactory {

	private static final Logger log = LoggerFactory.getLogger(HttpClientFactory.class);

	/** 单次退避等待上限（毫秒），防止指数增长或恶意 Retry-After 长时间挂起线程 */
	static final long MAX_BACKOFF_MS = 30_000L;

	/** 默认按幂等语义重试的方法（HTTP 规范里可安全重试的） */
	private static final Set<HttpMethod> IDEMPOTENT = Set.of(
		HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.OPTIONS, HttpMethod.TRACE);

	private final HttpClientProperties properties;

	private final Environment environment;

	private final List<ClientHttpRequestInterceptor> interceptors;

	private final List<HttpClientCustomizer> customizers;

	public HttpClientFactory(HttpClientProperties properties, Environment environment,
							 List<ClientHttpRequestInterceptor> interceptors,
							 List<HttpClientCustomizer> customizers) {
		this.properties = Objects.requireNonNull(properties, "properties must not be null");
		this.environment = environment;
		this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
		this.customizers = customizers == null ? List.of() : List.copyOf(customizers);
	}

	/** 不接环境与拦截器链的简易形态（单元测试与手工装配用） */
	public HttpClientFactory(HttpClientProperties properties) {
		this(properties, null, List.of(), List.of());
	}

	/** 按接口注解创建代理（基地址按注解 → 注解指定的配置项 → 全局兜底的顺序解析） */
	public <T> T create(Class<T> clientType) {
		Objects.requireNonNull(clientType, "clientType must not be null");
		if (!clientType.isInterface()) {
			throw new IllegalArgumentException("@HttpClient 只能用于接口：" + clientType.getName());
		}
		HttpClient meta = clientType.getAnnotation(HttpClient.class);
		if (meta == null) {
			throw new IllegalArgumentException(clientType.getName() + " 缺少 @HttpClient 注解");
		}
		String name = meta.name().isBlank() ? clientType.getSimpleName() : meta.name();
		String baseUrl = resolveBaseUrl(meta);
		if (baseUrl.isBlank()) {
			throw new IllegalStateException("声明式 HTTP 客户端「" + name + "」没有基地址："
				+ "在 @HttpClient(baseUrl=...) 里写明，或配 mugsun.http.base-url，或用 baseUrlProperty 指向一个配置项");
		}
		RestClient restClient = buildRestClient(name, baseUrl);
		var proxyBuilder = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient));
		if (environment != null) {
			proxyBuilder.embeddedValueResolver(this::resolvePlaceholders);
		}
		T inner = proxyBuilder.build().createClient(clientType);
		Bulkhead bulkhead = new Bulkhead(name,
			properties.getBulkhead().getMaxConcurrentCalls(), properties.getBulkhead().getMaxWaitDuration());
		InvocationHandler handler = new GuardedInvocationHandler(clientType, inner, name, bulkhead);
		@SuppressWarnings("unchecked")
		T proxy = (T) Proxy.newProxyInstance(clientType.getClassLoader(), new Class<?>[]{clientType}, handler);
		log.debug("声明式 HTTP 客户端「{}」已创建，基地址 {}", name, baseUrl);
		return proxy;
	}

	private String resolveBaseUrl(HttpClient meta) {
		String configured = null;
		if (environment != null && !meta.baseUrlProperty().isBlank()) {
			configured = environment.getProperty(meta.baseUrlProperty());
		}
		String candidate = configured != null && !configured.isBlank()
			? configured
			: (meta.baseUrl().isBlank() ? properties.getBaseUrl() : meta.baseUrl());
		return candidate == null ? "" : resolvePlaceholders(candidate.strip());
	}

	private String resolvePlaceholders(String value) {
		return environment == null ? value : environment.resolvePlaceholders(value);
	}

	private RestClient buildRestClient(String name, String baseUrl) {
		SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
		requestFactory.setConnectTimeout(toMillis(properties.getConnectTimeout()));
		requestFactory.setReadTimeout(toMillis(properties.getReadTimeout()));
		RestClient.Builder builder = RestClient.builder()
			.baseUrl(baseUrl)
			.requestFactory(requestFactory);
		for (ClientHttpRequestInterceptor interceptor : interceptors) {
			builder.requestInterceptor(interceptor);
		}
		for (HttpClientCustomizer customizer : customizers) {
			customizer.customize(builder, name, baseUrl);
		}
		return builder.build();
	}

	/**
	 * 静态解析方法最终幂等 HTTP 动词（fail-closed）：
	 * <ul>
	 *   <li>含 {@link HttpMethod} 或 {@code Optional<HttpMethod>} 动态参数时返回 {@code null}（默认不重试）；</li>
	 *   <li>支持父接口继承与元注解合并（{@code @GetExchange}/{@code @HttpExchange}），方法未写动词时回溯声明类与客户端接口；</li>
	 *   <li>动词比较忽略大小写；空字符串或非幂等/未知方法不回退 {@code GET}。</li>
	 * </ul>
	 */
	static HttpMethod resolveStaticMethod(Class<?> clientType, Method method) {
		for (int i = 0; i < method.getParameterCount(); i++) {
			if (new MethodParameter(method, i).nestedIfOptional().getNestedParameterType() == HttpMethod.class) {
				return null;
			}
		}
		String raw = extractExchangeMethod(AnnotatedElementUtils.findMergedAnnotation(method, HttpExchange.class));
		if (raw == null) {
			raw = extractExchangeMethod(
				AnnotatedElementUtils.findMergedAnnotation(method.getDeclaringClass(), HttpExchange.class));
		}
		if (raw == null && method.getDeclaringClass() != clientType) {
			raw = extractExchangeMethod(AnnotatedElementUtils.findMergedAnnotation(clientType, HttpExchange.class));
		}
		if (raw == null) {
			return null;
		}
		String upper = raw.toUpperCase(Locale.ROOT);
		for (HttpMethod candidate : IDEMPOTENT) {
			if (candidate.name().equalsIgnoreCase(upper)) {
				return candidate;
			}
		}
		return null;
	}

	private static String extractExchangeMethod(HttpExchange exchange) {
		if (exchange == null || exchange.method() == null) {
			return null;
		}
		String trimmed = exchange.method().trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	private static int toMillis(Duration duration) {
		long millis = duration == null ? 0 : duration.toMillis();
		return (int) Math.min(Math.max(millis, 0), Integer.MAX_VALUE);
	}

	/** 外层守护代理：重试 + 单次尝试级舱壁；真实调用委托给 HttpServiceProxyFactory 的内层代理 */
	private final class GuardedInvocationHandler implements InvocationHandler {

		private final Class<?> clientType;

		private final Object inner;

		private final String name;

		private final Bulkhead bulkhead;

		GuardedInvocationHandler(Class<?> clientType, Object inner, String name, Bulkhead bulkhead) {
			this.clientType = clientType;
			this.inner = inner;
			this.name = name;
			this.bulkhead = bulkhead;
		}

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			if (method.getDeclaringClass() == Object.class) {
				return handleObjectMethod(proxy, method, args);
			}
			if (method.isDefault()) {
				return InvocationHandler.invokeDefault(proxy, method, args);
			}
			return invokeWithRetry(method, args);
		}

		private Object invokeWithRetry(Method method, Object[] args) throws Throwable {
			int maxAttempts = properties.getRetry().getMaxAttempts();
			Duration wait = properties.getRetry().getWaitDuration();
			for (int attempt = 1; ; attempt++) {
				if (!bulkhead.tryAcquire()) {
					throw new BulkheadFullException(name);
				}
				Throwable failure;
				try {
					return method.invoke(inner, args);
				} catch (InvocationTargetException e) {
					failure = e.getCause() == null ? e : e.getCause();
				} finally {
					// 退避等待前立即归还并发信号量，避免重试睡眠拖垮舱壁吞吐。
					bulkhead.release();
				}
				if (attempt >= maxAttempts || !retryable(method, failure)) {
					throw failure;
				}
				long delayMs = computeBackoffMs(attempt, wait, failure);
				log.debug("声明式 HTTP 调用「{}」.{} 第 {} 次失败（{}），等待 {}ms 后重试",
					name, method.getName(), attempt, failure.toString(), delayMs);
				sleepQuietly(delayMs);
			}
		}

		private boolean retryable(Method method, Throwable cause) {
			if (!isRetryableCause(cause)) {
				return false;
			}
			if (properties.getRetry().isNonIdempotent()) {
				return true;
			}
			HttpMethod resolved = resolveStaticMethod(clientType, method);
			return resolved != null && IDEMPOTENT.contains(resolved);
		}

		private boolean isRetryableCause(Throwable cause) {
			if (cause instanceof ResourceAccessException || cause instanceof HttpServerErrorException) {
				return true;
			}
			return cause instanceof HttpStatusCodeException status
				&& status.getStatusCode().value() == 429;
		}

		private long computeBackoffMs(int attempt, Duration baseWait, Throwable cause) {
			long retryAfterMs = parseRetryAfterMs(cause);
			if (retryAfterMs >= 0L) {
				return Math.min(retryAfterMs, MAX_BACKOFF_MS);
			}
			if (baseWait == null || baseWait.isZero() || baseWait.isNegative()) {
				return 0L;
			}
			long baseMs = Math.min(baseWait.toMillis(), MAX_BACKOFF_MS);
			int shift = Math.min(Math.max(attempt - 1, 0), 6);
			long expMs = Math.min(baseMs << shift, MAX_BACKOFF_MS);
			long half = expMs / 2L;
			long spread = Math.max(1L, expMs - half + 1L);
			return Math.min(half + ThreadLocalRandom.current().nextLong(spread), MAX_BACKOFF_MS);
		}

		private long parseRetryAfterMs(Throwable cause) {
			if (!(cause instanceof HttpStatusCodeException status)) {
				return -1L;
			}
			HttpHeaders headers = status.getResponseHeaders();
			if (headers == null) {
				return -1L;
			}
			String raw = headers.getFirst(HttpHeaders.RETRY_AFTER);
			if (raw == null || raw.isBlank()) {
				return -1L;
			}
			String value = raw.trim();
			try {
				long seconds = Long.parseLong(value);
				return seconds <= 0L ? 0L : Math.min(seconds * 1000L, MAX_BACKOFF_MS);
			} catch (NumberFormatException ignored) {
				try {
					long targetMs = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
						.toInstant().toEpochMilli();
					long delta = targetMs - System.currentTimeMillis();
					return delta <= 0L ? 0L : Math.min(delta, MAX_BACKOFF_MS);
				} catch (DateTimeParseException ignoredDate) {
					return -1L;
				}
			}
		}

		private void sleepQuietly(long millis) throws InterruptedException {
			if (millis <= 0L) {
				return;
			}
			Thread.sleep(millis);
		}

		private Object handleObjectMethod(Object proxy, Method method, Object[] args) {
			return switch (method.getName()) {
				case "toString" -> "HttpClientProxy[" + clientType.getSimpleName() + "->" + name + "]";
				case "hashCode" -> System.identityHashCode(proxy);
				case "equals" -> proxy == args[0];
				default -> throw new IllegalStateException("不支持的 Object 方法：" + method.getName());
			};
		}
	}
}
