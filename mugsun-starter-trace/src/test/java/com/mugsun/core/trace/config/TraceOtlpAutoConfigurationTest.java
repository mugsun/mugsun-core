package com.mugsun.core.trace.config;

import com.mugsun.core.trace.TraceObservations;
import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.TraceSegment;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OTLP 链路桥接自动装配（无循环依赖与 W3C TraceSegment 同 traceId 映射）")
class TraceOtlpAutoConfigurationTest {

	private final ApplicationContextRunner withObservationRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(
			ObservationAutoConfiguration.class,
			MugsunTraceAutoConfiguration.class
		));

	private static SpanProcessor capturingProcessor(List<SpanData> recorded) {
		return new SpanProcessor() {
			@Override
			public void onStart(io.opentelemetry.context.Context parentContext, ReadWriteSpan span) {
			}

			@Override
			public boolean isStartRequired() {
				return false;
			}

			@Override
			public void onEnd(ReadableSpan span) {
				recorded.add(span.toSpanData());
			}

			@Override
			public boolean isEndRequired() {
				return true;
			}
		};
	}

	@Test
	@DisplayName("与 Spring Boot 4 ObservationAutoConfiguration 协同装配无循环依赖，且 W3C TraceSegment 无损桥接同 traceId 父子 Span")
	void worksWithObservationAutoConfigurationWithoutCircularDependencyAndPreservesW3cTraceTree() {
		List<SpanData> recorded = new CopyOnWriteArrayList<>();

		withObservationRunner
			.withPropertyValues(
				"spring.application.name=mugsun-system",
				"mugsun.trace.otlp.enabled=true",
				"mugsun.trace.otlp.endpoint=http://127.0.0.1:4318/v1/traces"
			)
			.withBean(SpanProcessor.class, () -> capturingProcessor(recorded))
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(ObservationRegistry.class);
				assertThat(ctx).hasSingleBean(SdkTracerProvider.class);
				assertThat(ctx).hasBean("mugsunTraceOtlpObservationHandler");

				ObservationRegistry registry = ctx.getBean(ObservationRegistry.class);

				String sharedTraceId = "0af7651916cd43dd8448eb211c80319c";
				String gatewaySpanId = "b7ad6b7169203331";
				String systemSpanId = "00f067aa0ba902b7";

				TraceSegment gatewaySeg = new TraceSegment(sharedTraceId, gatewaySpanId, null, "01", true);
				Observation gwObs = TraceObservations.start(registry, TraceObservations.SERVER_OBSERVATION_NAME, gatewaySeg);
				gwObs.lowCardinalityKeyValue("http.route", "/api/demo");
				try (Observation.Scope ignored = gwObs.openScope()) {
					// 模拟网关入站处理
				} finally {
					gwObs.stop();
				}

				TraceSegment systemSeg = new TraceSegment(sharedTraceId, systemSpanId, gatewaySpanId, "01", true);
				Observation sysObs = TraceObservations.start(registry, TraceObservations.SERVER_OBSERVATION_NAME, systemSeg);
				try (Observation.Scope ignored = sysObs.openScope()) {
					sysObs.error(new IllegalStateException("downstream-boom"));
				} finally {
					sysObs.stop();
				}

				assertThat(recorded).hasSize(2);

				SpanData gwSpan = recorded.get(0);
				assertThat(gwSpan.getTraceId()).isEqualTo(sharedTraceId);
				assertThat(gwSpan.getSpanId()).isEqualTo(gatewaySpanId);
				assertThat(gwSpan.getParentSpanContext().isValid()).isFalse();
				assertThat(gwSpan.getAttributes().get(AttributeKey.stringKey("http.route"))).isEqualTo("/api/demo");

				SpanData sysSpan = recorded.get(1);
				assertThat(sysSpan.getTraceId()).isEqualTo(sharedTraceId);
				assertThat(sysSpan.getSpanId()).isEqualTo(systemSpanId);
				assertThat(sysSpan.getParentSpanId()).isEqualTo(gatewaySpanId);
				assertThat(sysSpan.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
				assertThat(sysSpan.getResource().getAttributes()
					.get(AttributeKey.stringKey("service.name")))
					.isEqualTo("mugsun-system");
			});
	}

	@Test
	@DisplayName("普通未携带 TraceSegment 的 Observation 仍按默认 OTel Tracer 正常落 Span")
	void genericObservationWithoutTraceSegmentStillProducesSpan() {
		List<SpanData> recorded = new CopyOnWriteArrayList<>();

		withObservationRunner
			.withPropertyValues(
				"mugsun.trace.otlp.enabled=true",
				"mugsun.trace.otlp.service-name=custom-svc",
				"mugsun.trace.otlp.endpoint=http://127.0.0.1:4318/v1/traces"
			)
			.withBean(SpanProcessor.class, () -> capturingProcessor(recorded))
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				ObservationRegistry registry = ctx.getBean(ObservationRegistry.class);
				Observation obs = Observation.start("biz.job", registry);
				try (Observation.Scope ignored = obs.openScope()) {
					// noop
				} finally {
					obs.stop();
				}
				assertThat(recorded).hasSize(1);
				assertThat(recorded.get(0).getName()).isEqualTo("biz.job");
				assertThat(recorded.get(0).getResource().getAttributes()
					.get(AttributeKey.stringKey("service.name")))
					.isEqualTo("custom-svc");
			});
	}

	@Test
	@DisplayName("未引入 ObservationAutoConfiguration 时，兜底注册表自动挂载处理器并无损桥接 TraceSegment")
	void standaloneFallbackRegistryWiresHandlerAndBridgesSegment() {
		List<SpanData> recorded = new CopyOnWriteArrayList<>();

		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class))
			.withPropertyValues(
				"spring.application.name=standalone-app",
				"mugsun.trace.otlp.enabled=true",
				"mugsun.trace.otlp.endpoint=http://127.0.0.1:4318/v1/traces"
			)
			.withBean(SpanProcessor.class, () -> capturingProcessor(recorded))
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				ObservationRegistry registry = ctx.getBean(ObservationRegistry.class);
				TraceSegment seg = new TraceSegment(
					"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, "01", true);
				Observation obs = TraceObservations.start(registry, TraceObservations.CLIENT_OBSERVATION_NAME, seg);
				try (Observation.Scope ignored = obs.openScope()) {
					// noop
				} finally {
					obs.stop();
				}
				assertThat(recorded).hasSize(1);
				assertThat(recorded.get(0).getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
				assertThat(recorded.get(0).getSpanId()).isEqualTo("00f067aa0ba902b7");
			});
	}

	@Test
	@DisplayName("真实 OtlpHttpSpanExporter 能将 Span 异步批量推送至 HTTP /v1/traces 端点")
	void realOtlpHttpExporterPostsSpansToEndpoint() throws Exception {
		CountDownLatch received = new CountDownLatch(1);
		AtomicInteger receivedBytes = new AtomicInteger(0);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/traces", exchange -> {
			byte[] body = exchange.getRequestBody().readAllBytes();
			receivedBytes.addAndGet(body.length);
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
			received.countDown();
		});
		server.start();
		try {
			int port = server.getAddress().getPort();
			withObservationRunner
				.withPropertyValues(
					"spring.application.name=mugsun-gateway",
					"mugsun.trace.otlp.enabled=true",
					"mugsun.trace.otlp.endpoint=http://127.0.0.1:" + port + "/v1/traces",
					"mugsun.trace.otlp.timeout=3s"
				)
				.run(ctx -> {
					assertThat(ctx).hasNotFailed();
					ObservationRegistry registry = ctx.getBean(ObservationRegistry.class);
					SdkTracerProvider provider = ctx.getBean(SdkTracerProvider.class);
					TraceSegment seg = new TraceSegment(
						"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, "01", true);
					Observation obs = TraceObservations.start(registry, TraceObservations.SERVER_OBSERVATION_NAME, seg);
					try (Observation.Scope ignored = obs.openScope()) {
						// noop
					} finally {
						obs.stop();
					}
					CompletableResultCode flush = provider.forceFlush();
					flush.join(5, TimeUnit.SECONDS);
					assertThat(flush.isSuccess()).isTrue();
				});
			assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(receivedBytes.get()).isGreaterThan(0);
		} finally {
			server.stop(0);
		}
	}

	@Test
	@DisplayName("类路径缺少 OpenTelemetry / Micrometer Tracing 时安全跳过 OTLP 装配且正常启动")
	void skipsOtlpCleanlyWhenOptionalOtelDependenciesAbsent() {
		new ApplicationContextRunner()
			.withClassLoader(new FilteredClassLoader("io.opentelemetry", "io.micrometer.tracing"))
			.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class))
			.withPropertyValues("mugsun.trace.otlp.enabled=true")
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(TraceResolver.class);
				assertThat(ctx).doesNotHaveBean("mugsunOtlpSdkTracerProvider");
				assertThat(ctx).doesNotHaveBean("mugsunTraceOtlpObservationHandler");
			});
	}
}
