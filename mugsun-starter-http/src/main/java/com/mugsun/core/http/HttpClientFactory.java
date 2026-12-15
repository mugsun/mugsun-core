package com.mugsun.core.http;

import com.mugsun.core.http.annotation.HttpClient;
import com.mugsun.core.http.config.HttpClientProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;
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
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 声明式 HTTP 客户端代理工厂：为标注了 {@link HttpClient} 的接口生成代理，
 * 方法上用 Spring 的 {@code @GetExchange}/{@code @PostExchange} 等声明路径与参数，
 * 底层由 {@link HttpServiceProxyFactory} + {@link RestClient} 执行真实调用。
 *
 * <p>每次调用依次经过：舱壁占名额（满了抛 {@link BulkheadFullException}，调用没发出去）→
 * 重试循环（连接失败/5xx/429 且方法幂等（或配置放行非幂等）才重试，见 {@link HttpClientProperties.Retry}）→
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

	private static int toMillis(Duration duration) {
		long millis = duration == null ? 0 : duration.toMillis();
		return (int) Math.min(Math.max(millis, 0), Integer.MAX_VALUE);
	}

	/** 外层守护代理：舱壁 + 重试；真实调用委托给 HttpServiceProxyFactory 的内层代理 */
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
			if (!bulkhead.tryAcquire()) {
				throw new BulkheadFullException(name);
			}
			try {
				return invokeWithRetry(method, args);
			} finally {
				bulkhead.release();
			}
		}

		private Object invokeWithRetry(Method method, Object[] args) throws Throwable {
			int maxAttempts = properties.getRetry().getMaxAttempts();
			Duration wait = properties.getRetry().getWaitDuration();
			int attempt = 0;
			while (true) {
				attempt++;
				try {
					return method.invoke(inner, args);
				} catch (InvocationTargetException e) {
					Throwable cause = e.getCause() == null ? e : e.getCause();
					if (attempt >= maxAttempts || !retryable(method, cause)) {
						throw cause;
					}
					log.debug("声明式 HTTP 调用「{}」.{} 第 {} 次失败（{}），等待后重试",
						name, method.getName(), attempt, cause.toString());
					waitBeforeRetry(wait);
				}
			}
		}

		private boolean retryable(Method method, Throwable cause) {
			if (!isRetryableCause(cause)) {
				return false;
			}
			if (properties.getRetry().isNonIdempotent()) {
				return true;
			}
			return IDEMPOTENT.contains(httpMethodOf(method));
		}

		private boolean isRetryableCause(Throwable cause) {
			if (cause instanceof ResourceAccessException || cause instanceof HttpServerErrorException) {
				return true;
			}
			return cause instanceof HttpStatusCodeException status
				&& status.getStatusCode().value() == 429;
		}

		private HttpMethod httpMethodOf(Method method) {
			HttpExchange exchange = AnnotatedElementUtils.findMergedAnnotation(method, HttpExchange.class);
			if (exchange == null || exchange.method() == null || exchange.method().isBlank()) {
				return HttpMethod.GET;
			}
			try {
				return HttpMethod.valueOf(exchange.method().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				return HttpMethod.GET;
			}
		}

		private void waitBeforeRetry(Duration wait) throws InterruptedException {
			if (wait == null || wait.isZero() || wait.isNegative()) {
				return;
			}
			Thread.sleep(wait.toMillis());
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
