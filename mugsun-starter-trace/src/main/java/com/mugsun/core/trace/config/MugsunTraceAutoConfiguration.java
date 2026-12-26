package com.mugsun.core.trace.config;

import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.client.TracePropagationClientInterceptor;
import com.mugsun.core.trace.web.TraceServletFilter;
import com.mugsun.core.trace.web.TraceWebFilter;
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
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;

/**
 * 链路追踪自动装配（默认开启，{@code mugsun.trace.enabled=false} 关闭）：
 * <ul>
 * <li>Servlet 应用注册 {@link TraceServletFilter}，WebFlux 应用注册 {@link TraceWebFilter}
 *（两栈互斥由应用类型决定，与 i18n starter 的 Servlet 子装配同形）；</li>
 * <li>出站传播拦截器 {@link TracePropagationClientInterceptor} 始终注册成 Bean，
 * mugsun-starter-http 收集拦截器 Bean 时会自动带上它；</li>
 * <li>OTLP 导出默认关：{@code mugsun.trace.otlp.enabled=true} 且类路径上有 micrometer-tracing-otel 桥与
 * OTLP 导出器时，才建 SDK tracer 提供方、桥接 tracer 并把 tracing 观察处理器挂到注册表上。
 * 已经用 Spring Boot 的 {@code spring-boot-micrometer-tracing-opentelemetry} 装配的不要再开此开关（二选一）。</li>
 * </ul>
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.trace", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(TraceProperties.class)
public class MugsunTraceAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public TraceResolver traceResolver(TraceProperties properties) {
		return new TraceResolver(properties.isSampled());
	}

	/** 出站传播拦截器：http starter 的拦截器链靠收集本类型的 Bean 衔接（按名缺失才不注册，允许替换实现） */
	@Bean(name = "mugsunTracePropagationInterceptor")
	@ConditionalOnMissingBean(name = "mugsunTracePropagationInterceptor")
	public TracePropagationClientInterceptor mugsunTracePropagationInterceptor() {
		return new TracePropagationClientInterceptor();
	}

	/** 只在 Servlet 应用里才有的入站过滤器 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	@ConditionalOnClass(name = "org.springframework.web.filter.OncePerRequestFilter")
	static class ServletTraceConfiguration {

		@Bean
		@ConditionalOnMissingBean(TraceServletFilter.class)
		TraceServletFilter mugsunTraceServletFilter(TraceResolver resolver,
				ObjectProvider<ObservationRegistry> registries) {
			return new TraceServletFilter(resolver, registries);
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
	 * 导出走 OTLP HTTP（JDK 发送器）、批量异步刷出；采样用 parentbased（尊重上游标志），根采样看 {@code mugsun.trace.sampled}。
	 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnProperty(prefix = "mugsun.trace.otlp", name = "enabled", havingValue = "true")
	@ConditionalOnClass(name = {
		"io.micrometer.tracing.otel.bridge.OtelTracer",
		"io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter",
		"io.micrometer.tracing.handler.DefaultTracingObservationHandler"
	})
	static class OtlpTraceConfiguration {

		/** 没有 Boot 的注册表 Bean（没引 actuator）但开了 OTLP 时，补一个进程内注册表给过滤器与处理器共用 */
		@Bean
		@ConditionalOnMissingBean(ObservationRegistry.class)
		ObservationRegistry mugsunTraceObservationRegistry() {
			return ObservationRegistry.create();
		}

		@Bean(name = "mugsunOtlpSdkTracerProvider")
		@ConditionalOnMissingBean(name = "mugsunOtlpSdkTracerProvider")
		SdkTracerProvider mugsunOtlpSdkTracerProvider(TraceProperties properties, Environment environment) {
			TraceProperties.Otlp otlp = properties.getOtlp();
			if (otlp.getEndpoint() == null || otlp.getEndpoint().isBlank()) {
				throw new IllegalStateException("mugsun.trace.otlp.endpoint 不能为空（OTLP 收集器 traces 地址）");
			}
			Duration timeout = otlp.getTimeout() == null ? Duration.ofSeconds(10) : otlp.getTimeout();
			String serviceName = serviceName(properties, environment);
			var exporter = OtlpHttpSpanExporter.builder()
				.setEndpoint(otlp.getEndpoint())
				.setTimeout(timeout)
				.build();
			return SdkTracerProvider.builder()
				.setResource(Resource.getDefault().merge(
					Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), serviceName))))
				.setSampler(properties.isSampled()
					? Sampler.parentBased(Sampler.alwaysOn())
					: Sampler.parentBased(Sampler.alwaysOff()))
				.addSpanProcessor(BatchSpanProcessor.builder(exporter).build())
				.build();
		}

		@Bean(name = "mugsunOtlpTracer")
		@ConditionalOnMissingBean(name = "mugsunOtlpTracer")
		Tracer mugsunOtlpTracer(SdkTracerProvider provider, TraceProperties properties, Environment environment) {
			String serviceName = serviceName(properties, environment);
			// EventPublisher 只用来发桥内的内部事件（给调试钩子用），这里不订阅，给空实现
			return new OtelTracer(provider.get(serviceName), new OtelCurrentTraceContext(), event -> {
			});
		}

		/** 把 tracing 观察处理器挂到注册表：从此观察落成的 span 经上面的 tracer 发往收集器 */
		@Bean(name = "mugsunTraceOtlpObservationHandler")
		@ConditionalOnMissingBean(name = "mugsunTraceOtlpObservationHandler")
		DefaultTracingObservationHandler mugsunTraceOtlpObservationHandler(Tracer tracer,
				ObjectProvider<ObservationRegistry> registries) {
			DefaultTracingObservationHandler handler = new DefaultTracingObservationHandler(tracer);
			ObservationRegistry registry = registries.getIfAvailable();
			if (registry != null) {
				registry.observationConfig().observationHandler(handler);
			}
			return handler;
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
