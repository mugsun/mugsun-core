package com.mugsun.core.trace.config;

import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.client.TracePropagationClientInterceptor;
import com.mugsun.core.trace.web.TraceServletFilter;
import com.mugsun.core.trace.web.TraceWebFilter;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.EnumSet;

/**
 * 链路追踪自动装配（默认开启，{@code mugsun.trace.enabled=false} 关闭）：
 * <ul>
 * <li>Servlet 应用注册 {@link TraceServletFilter}，WebFlux 应用注册 {@link TraceWebFilter}
 * （两栈互斥由应用类型决定，与 i18n starter 的 Servlet 子装配同形）；</li>
 * <li>有 spring-web 时注册出站传播拦截器 {@link TracePropagationClientInterceptor}，
 * mugsun-starter-http 收集拦截器 Bean 时会自动带上它；</li>
 * <li>OTLP 导出默认关：{@code mugsun.trace.otlp.enabled=true} 且类路径上有 micrometer-tracing-otel 桥与
 * OTLP 导出器时，装配 SDK tracer 提供方、无损桥接 W3C {@code TraceSegment} 的观察处理器与批量导出器，
 * 由 Spring Boot {@code ObservationAutoConfiguration} 或兜底注册表自动挂载，零循环依赖。</li>
 * </ul>
 */
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration")
@ConditionalOnProperty(prefix = "mugsun.trace", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(TraceProperties.class)
public class MugsunTraceAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public TraceResolver traceResolver(TraceProperties properties) {
		return new TraceResolver(properties.isSampled());
	}

	/** 隔离 spring-web 返回类型；非 Web 应用也可以只使用出站 HTTP 客户端。 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "org.springframework.http.client.ClientHttpRequestInterceptor")
	static class ClientTraceConfiguration {

		@Bean(name = "mugsunTracePropagationInterceptor")
		@ConditionalOnMissingBean(name = "mugsunTracePropagationInterceptor")
		TracePropagationClientInterceptor mugsunTracePropagationInterceptor() {
			return new TracePropagationClientInterceptor();
		}
	}

	/** 只在 Servlet 应用里才有的入站过滤器 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	@ConditionalOnClass(name = {"org.springframework.web.filter.OncePerRequestFilter", "jakarta.servlet.Filter",
		"org.springframework.boot.web.servlet.FilterRegistrationBean"})
	static class ServletTraceConfiguration {

		@Bean
		@ConditionalOnMissingBean(TraceServletFilter.class)
		TraceServletFilter mugsunTraceServletFilter(TraceResolver resolver,
				ObjectProvider<ObservationRegistry> registries) {
			return new TraceServletFilter(resolver, registries);
		}

		@Bean
		@ConditionalOnMissingBean(name = "mugsunTraceServletFilterRegistration")
		FilterRegistrationBean<TraceServletFilter> mugsunTraceServletFilterRegistration(TraceServletFilter filter) {
			var registration = new FilterRegistrationBean<>(filter);
			registration.setOrder(TraceServletFilter.ORDER);
			registration.setAsyncSupported(true);
			registration.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR));
			return registration;
		}
	}

	/** 只在 WebFlux 应用里才有的入站过滤器 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
	@ConditionalOnClass(name = "org.springframework.web.server.WebFilter")
	static class ReactiveTraceConfiguration {

		@Bean
		@ConditionalOnMissingBean(TraceWebFilter.class)
		TraceWebFilter mugsunTraceWebFilter(TraceResolver resolver,
				ObjectProvider<ObservationRegistry> registries) {
			return new TraceWebFilter(resolver, registries);
		}
	}

	/**
	 * OTLP 导出子装配：开关默认关，类不在类路径上时整个子装配跳过（不报错）。
	 * 导出走 OTLP HTTP、批量异步刷出；通过 {@code SegmentAwareIdGenerator} 与
	 * {@code SegmentTracingObservationHandler} 无损保持 W3C {@code TraceSegment} 的 {@code traceId}/{@code spanId}/{@code parentSpanId}。
	 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnProperty(prefix = "mugsun.trace.otlp", name = "enabled", havingValue = "true")
	@ConditionalOnClass(name = {
		"io.micrometer.tracing.otel.bridge.OtelTracer",
		"io.opentelemetry.sdk.trace.SdkTracerProvider",
		"io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter",
		"io.micrometer.tracing.handler.DefaultTracingObservationHandler"
	})
	static class OtlpTraceConfiguration {

		private static final Duration BATCH_SCHEDULE_DELAY = Duration.ofSeconds(1);

		/**
		 * 仅在未引入 Spring Boot {@code ObservationAutoConfiguration} 时补一个进程内注册表，
		 * 并主动收集全部 {@link ObservationHandler} 挂载，保证单向依赖（无循环引用）。
		 */
		@Bean
		@ConditionalOnMissingBean(ObservationRegistry.class)
		ObservationRegistry mugsunTraceObservationRegistry(ObjectProvider<ObservationHandler<?>> handlers) {
			ObservationRegistry registry = ObservationRegistry.create();
			handlers.orderedStream().forEach(handler -> registry.observationConfig().observationHandler(handler));
			return registry;
		}

		@Bean(name = "mugsunOtlpSpanProcessor")
		@ConditionalOnMissingBean(SpanProcessor.class)
		SpanProcessor mugsunOtlpSpanProcessor(TraceProperties properties) {
			TraceProperties.Otlp otlp = properties.getOtlp();
			if (otlp.getEndpoint() == null || otlp.getEndpoint().isBlank()) {
				throw new IllegalStateException("mugsun.trace.otlp.endpoint 不能为空（OTLP 收集器 traces 地址）");
			}
			Duration timeout = otlp.getTimeout() == null ? Duration.ofSeconds(10) : otlp.getTimeout();
			OtlpHttpSpanExporter exporter = OtlpHttpSpanExporter.builder()
				.setEndpoint(otlp.getEndpoint().strip())
				.setTimeout(timeout)
				.build();
			return BatchSpanProcessor.builder(exporter)
				.setScheduleDelay(BATCH_SCHEDULE_DELAY)
				.build();
		}

		@Bean(name = "mugsunOtlpSdkTracerProvider", destroyMethod = "close")
		@ConditionalOnMissingBean(SdkTracerProvider.class)
		SdkTracerProvider mugsunOtlpSdkTracerProvider(
				TraceProperties properties,
				Environment environment,
				ObjectProvider<SpanProcessor> spanProcessorProvider) {
			String serviceName = serviceName(properties, environment);
			var builder = SdkTracerProvider.builder()
				.setIdGenerator(OtlpSegmentTracingSupport.SegmentAwareIdGenerator.INSTANCE)
				.setResource(Resource.getDefault().merge(
					Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), serviceName))))
				.setSampler(properties.isSampled()
					? Sampler.parentBased(Sampler.alwaysOn())
					: Sampler.parentBased(Sampler.alwaysOff()));
			spanProcessorProvider.orderedStream().forEach(builder::addSpanProcessor);
			return builder.build();
		}

		@Bean(name = "mugsunOtlpTracer")
		@ConditionalOnMissingBean(Tracer.class)
		Tracer mugsunOtlpTracer(SdkTracerProvider provider, TraceProperties properties, Environment environment) {
			String serviceName = serviceName(properties, environment);
			// EventPublisher 只用来发桥内的内部事件（给调试钩子用），这里不订阅，给空实现
			return new OtelTracer(provider.get(serviceName), new OtelCurrentTraceContext(), event -> {
			});
		}

		/**
		 * 注册 W3C {@code TraceSegment} 感知的追踪观察处理器，不反向注入 {@link ObservationRegistry}，
		 * 由 Spring Boot {@code ObservationRegistryPostProcessor}（或兜底注册表）自动收集绑定，彻底杜绝循环依赖。
		 */
		@Bean(name = "mugsunTraceOtlpObservationHandler")
		@ConditionalOnMissingBean(name = "mugsunTraceOtlpObservationHandler")
		DefaultTracingObservationHandler mugsunTraceOtlpObservationHandler(
				Tracer tracer,
				SdkTracerProvider provider,
				TraceProperties properties,
				Environment environment) {
			String serviceName = serviceName(properties, environment);
			return new OtlpSegmentTracingSupport.SegmentTracingObservationHandler(tracer, provider.get(serviceName));
		}

		private static String serviceName(TraceProperties properties, Environment environment) {
			String configured = properties.getOtlp().getServiceName();
			if (configured != null && !configured.isBlank()) {
				return configured.strip();
			}
			String applicationName = environment.getProperty("spring.application.name");
			return applicationName == null || applicationName.isBlank() ? "mugsun" : applicationName.strip();
		}
	}
}
