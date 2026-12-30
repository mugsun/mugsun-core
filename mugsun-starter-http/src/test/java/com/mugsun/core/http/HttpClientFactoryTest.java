package com.mugsun.core.http;

import com.mugsun.core.http.annotation.HttpClient;
import com.mugsun.core.http.config.HttpClientProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 声明式调用冒烟：用 JDK 自带 HttpServer 当对端（随机端口），
 * 接口声明 → 代理 → 真实 HTTP 一条链走通，再钉重试与舱壁口径。
 */
class HttpClientFactoryTest {

	private HttpServer server;

	private int port;

	/** 按路径记最后一次请求的关键头与次数 */
	private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

	private final Map<String, String> lastCustomHeader = new ConcurrentHashMap<>();

	private final AtomicInteger flakyHits = new AtomicInteger();

	private final CountDownLatch slowEntered = new CountDownLatch(1);

	private final CountDownLatch slowRelease = new CountDownLatch(1);

	public interface BaseReadApi {

		@GetExchange("/flaky")
		String inheritedFlakyGet();
	}

	@HttpClient(name = "ping")
	public interface PingApi extends BaseReadApi {

		@GetExchange("/ping/{name}")
		String ping(@PathVariable String name);

		@GetExchange("/user/{id}")
		User user(@PathVariable long id);

		@GetExchange("/flaky")
		String flaky();

		@HttpExchange(method = "get", url = "/flaky")
		String lowerCaseGet();

		@GetExchange("/flaky")
		String dynamic(HttpMethod method);

		@GetExchange("/flaky")
		String optionalVerb(Optional<HttpMethod> method);

		@GetExchange("/retry-after")
		String retryAfter();

		@PostExchange("/echo")
		String echo(@RequestBody String body);

		@PostExchange("/flaky")
		String flakyPost();

		@GetExchange("/slow")
		String slow();
	}

	@HttpClient
	@HttpExchange(method = "POST")
	public interface TypeMappedPostApi {
		@HttpExchange("/flaky")
		String inheritedPost();
	}

	@HttpClient
	@HttpExchange(method = "GET")
	public interface TypeMappedGetApi {
		@HttpExchange("/flaky")
		String inheritedGet();
	}

	@HttpClient(name = "byprop", baseUrlProperty = "test.ping.base-url")
	public interface ByPropertyApi {

		@GetExchange("/ping/{name}")
		String ping(@PathVariable String name);
	}

	public record User(long id, String name) {
	}

	@BeforeEach
	void startServer() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/ping", exchange -> {
			hits.computeIfAbsent("/ping", k -> new AtomicInteger()).incrementAndGet();
			String custom = exchange.getRequestHeaders().getFirst("X-Custom");
			if (custom != null) {
				lastCustomHeader.put("/ping", custom);
			}
			String name = exchange.getRequestURI().getPath().substring("/ping/".length());
			respond(exchange, 200, "pong:" + name, "text/plain");
		});
		server.createContext("/user", exchange -> {
			respond(exchange, 200, "{\"id\":7,\"name\":\"n7\"}", "application/json");
		});
		server.createContext("/flaky", exchange -> {
			int kind = exchange.getRequestMethod().equals("POST") ? increment("flaky-post") : flakyHits.incrementAndGet();
			if (exchange.getRequestMethod().equals("GET")) {
				if (kind == 1) {
					respond(exchange, 500, "boom", "text/plain");
				} else {
					respond(exchange, 200, "recovered:" + kind, "text/plain");
				}
			} else {
				respond(exchange, 500, "boom", "text/plain");
			}
		});
		server.createContext("/retry-after", exchange -> {
			int n = increment("retry-after");
			if (n == 1) {
				exchange.getResponseHeaders().set(HttpHeaders.RETRY_AFTER, "1");
				respond(exchange, 429, "slow down", "text/plain");
			} else {
				respond(exchange, 200, "after-wait:" + n, "text/plain");
			}
		});
		server.createContext("/echo", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			respond(exchange, 200, "echo:" + body, "text/plain");
		});
		server.createContext("/slow", exchange -> {
			slowEntered.countDown();
			try {
				slowRelease.await(10, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			respond(exchange, 200, "slow-ok", "text/plain");
		});
		server.start();
		port = server.getAddress().getPort();
	}

	@AfterEach
	void stopServer() {
		slowRelease.countDown();
		server.stop(0);
	}

	private int increment(String key) {
		return hits.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
	}

	private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body, String contentType)
		throws java.io.IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", contentType);
		exchange.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private HttpClientProperties properties() {
		HttpClientProperties props = new HttpClientProperties();
		props.setBaseUrl("http://127.0.0.1:" + port);
		props.setConnectTimeout(Duration.ofSeconds(2));
		props.setReadTimeout(Duration.ofSeconds(5));
		props.getRetry().setMaxAttempts(3);
		props.getRetry().setWaitDuration(Duration.ofMillis(20));
		props.afterPropertiesSet();
		return props;
	}

	private static ClientHttpRequestInterceptor customHeaderInterceptor() {
		return (request, body, execution) -> {
			request.getHeaders().set("X-Custom", "yes");
			return execution.execute(request, body);
		};
	}

	@Test
	void declarativeGetCallWithPathVariableAndInterceptorChain() {
		HttpClientFactory factory = new HttpClientFactory(properties(), new MockEnvironment(),
			List.of(customHeaderInterceptor()), List.of());
		PingApi api = factory.create(PingApi.class);
		assertThat(api.ping("dix")).isEqualTo("pong:dix");
		assertThat(lastCustomHeader.get("/ping")).isEqualTo("yes");
		// Object 方法不走网络
		assertThat(api.toString()).contains("PingApi");
	}

	@Test
	void jsonBodyIsDeserializedToRecord() {
		PingApi api = new HttpClientFactory(properties()).create(PingApi.class);
		assertThat(api.user(7)).isEqualTo(new User(7, "n7"));
	}

	@Test
	void postBodyRoundTrips() {
		PingApi api = new HttpClientFactory(properties()).create(PingApi.class);
		assertThat(api.echo("hello")).isEqualTo("echo:hello");
	}

	@Test
	void baseUrlByPropertyResolves() {
		MockEnvironment env = new MockEnvironment();
		env.setProperty("test.ping.base-url", "http://127.0.0.1:" + port);
		ByPropertyApi api = new HttpClientFactory(properties(), env, List.of(), List.of()).create(ByPropertyApi.class);
		assertThat(api.ping("prop")).isEqualTo("pong:prop");
	}

	@Test
	void getIsRetriedAfterServerError() {
		PingApi api = new HttpClientFactory(properties()).create(PingApi.class);
		assertThat(api.flaky()).isEqualTo("recovered:2");
		assertThat(flakyHits.get()).isEqualTo(2);
	}

	@Test
	void postIsNotRetriedByDefault() {
		PingApi api = new HttpClientFactory(properties()).create(PingApi.class);
		assertThatThrownBy(api::flakyPost).isInstanceOf(HttpServerErrorException.class);
		assertThat(hits.get("flaky-post").get()).isEqualTo(1);
	}

	@Test
	void dynamicAndOptionalHttpMethodParametersAreNotRetriedByDefault() {
		PingApi api = new HttpClientFactory(properties()).create(PingApi.class);
		assertThatThrownBy(() -> api.dynamic(HttpMethod.POST)).isInstanceOf(HttpServerErrorException.class);
		assertThat(hits.get("flaky-post").get()).isOne();

		flakyHits.set(0);
		assertThatThrownBy(() -> api.dynamic(HttpMethod.GET)).isInstanceOf(HttpServerErrorException.class);
		assertThat(flakyHits.get()).isOne();

		assertThatThrownBy(() -> api.optionalVerb(Optional.of(HttpMethod.POST)))
			.isInstanceOf(HttpServerErrorException.class);
		assertThat(hits.get("flaky-post").get()).isEqualTo(2);

		flakyHits.set(0);
		assertThatThrownBy(() -> api.optionalVerb(Optional.of(HttpMethod.GET)))
			.isInstanceOf(HttpServerErrorException.class);
		assertThat(flakyHits.get()).isOne();

		flakyHits.set(0);
		assertThatThrownBy(() -> api.optionalVerb(Optional.empty()))
			.isInstanceOf(HttpServerErrorException.class);
		assertThat(flakyHits.get()).isOne();
	}

	@Test
	void typeLevelAndInheritedInterfaceMappingsPreserveIdempotencySemantics() throws Exception {
		TypeMappedPostApi postApi = new HttpClientFactory(properties()).create(TypeMappedPostApi.class);
		assertThatThrownBy(postApi::inheritedPost).isInstanceOf(HttpServerErrorException.class);
		assertThat(hits.get("flaky-post").get()).isOne();

		flakyHits.set(0);
		TypeMappedGetApi getApi = new HttpClientFactory(properties()).create(TypeMappedGetApi.class);
		assertThat(getApi.inheritedGet()).isEqualTo("recovered:2");

		flakyHits.set(0);
		PingApi child = new HttpClientFactory(properties()).create(PingApi.class);
		assertThat(child.inheritedFlakyGet()).isEqualTo("recovered:2");

		// 静态动词解析忽略大小写（小写 get 同样识别为幂等 GET；SimpleClientHttpRequestFactory 对非大写动词受 JDK 约束，
		// 用标准工厂包装或直接校验静态解析均可验证）
		assertThat(HttpClientFactory.resolveStaticMethod(PingApi.class, PingApi.class.getMethod("lowerCaseGet")))
			.isEqualTo(HttpMethod.GET);
		HttpClientCustomizer upperCaseFactory = (builder, name, url) ->
			builder.requestFactory((uri, method) -> new SimpleClientHttpRequestFactory()
				.createRequest(uri, HttpMethod.valueOf(method.name().toUpperCase(java.util.Locale.ROOT))));
		flakyHits.set(0);
		PingApi lowerClient = new HttpClientFactory(properties(), null, List.of(), List.of(upperCaseFactory))
			.create(PingApi.class);
		assertThat(lowerClient.lowerCaseGet()).isEqualTo("recovered:2");
	}

	@Test
	void customRequestFactoryStillRetriesIdempotentAndOptInNonIdempotent() {
		HttpClientCustomizer replace = (builder, name, url) ->
			builder.requestFactory(new SimpleClientHttpRequestFactory());
		PingApi api = new HttpClientFactory(properties(), null, List.of(customHeaderInterceptor()), List.of(replace))
			.create(PingApi.class);
		assertThat(api.flaky()).isEqualTo("recovered:2");
		assertThat(flakyHits.get()).isEqualTo(2);

		HttpClientProperties nonIdempotent = properties();
		nonIdempotent.getRetry().setNonIdempotent(true);
		PingApi optIn = new HttpClientFactory(nonIdempotent, null, List.of(), List.of(replace))
			.create(PingApi.class);
		assertThatThrownBy(() -> optIn.dynamic(HttpMethod.POST)).isInstanceOf(HttpServerErrorException.class);
		assertThat(hits.get("flaky-post").get()).isEqualTo(3);
	}

	@Test
	void retryAfterHeaderIsRespectedOn429() {
		HttpClientProperties props = properties();
		props.getRetry().setWaitDuration(Duration.ofMillis(10));
		PingApi api = new HttpClientFactory(props).create(PingApi.class);
		long start = System.nanoTime();
		assertThat(api.retryAfter()).isEqualTo("after-wait:2");
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertThat(elapsedMs).isGreaterThanOrEqualTo(800L);
	}

	@Test
	void bulkheadPermitIsReleasedDuringRetryBackoffSleep() throws Exception {
		HttpClientProperties props = properties();
		props.getBulkhead().setMaxConcurrentCalls(1);
		props.getBulkhead().setMaxWaitDuration(Duration.ZERO);
		props.getRetry().setWaitDuration(Duration.ofMillis(300));
		props.afterPropertiesSet();
		PingApi api = new HttpClientFactory(props).create(PingApi.class);

		try (var pool = Executors.newSingleThreadExecutor()) {
			var retrying = pool.submit(api::flaky);
			// 等待首次 500 返回后进入退避等待期，此时并发槽应已释放
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (flakyHits.get() == 0 && System.nanoTime() < deadline) {
				Thread.sleep(5);
			}
			Thread.sleep(30);
			assertThat(api.ping("during-backoff")).isEqualTo("pong:during-backoff");
			assertThat(retrying.get(5, TimeUnit.SECONDS)).isEqualTo("recovered:2");
		}
	}

	@Test
	void bulkheadRejectsWhenFullWithoutReachingServer() throws Exception {
		HttpClientProperties props = properties();
		props.getBulkhead().setMaxConcurrentCalls(1);
		props.getBulkhead().setMaxWaitDuration(Duration.ZERO);
		props.afterPropertiesSet();
		PingApi api = new HttpClientFactory(props).create(PingApi.class);

		Thread primer = new Thread(() -> api.slow());
		primer.start();
		assertThat(slowEntered.await(10, TimeUnit.SECONDS)).isTrue();
		assertThatThrownBy(api::slow).isInstanceOf(BulkheadFullException.class);
		slowRelease.countDown();
		primer.join(10_000);
		assertThat(primer.isAlive()).isFalse();
	}

	@Test
	void missingAnnotationIsRejected() {
		assertThatThrownBy(() -> new HttpClientFactory(properties()).create(String.class))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void missingBaseUrlIsRejected() {
		HttpClientProperties props = new HttpClientProperties();
		props.afterPropertiesSet();
		assertThatThrownBy(() -> new HttpClientFactory(props).create(PingApi.class))
			.isInstanceOf(IllegalStateException.class);
	}
}
