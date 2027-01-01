package com.mugsun.core.trace.web;

import com.mugsun.core.trace.MdcScope;
import com.mugsun.core.trace.TraceObservations;
import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * WebFlux 栈链路追踪过滤器：
 * 解析规则与 Servlet 栈一致（{@code X-Trace-Id} → {@code traceparent} → 生成新号），结果存放于
 * exchange 属性、Reactor Context（异步链路权威来源）以及尽力而为的 MDC（同步订阅调用返回时恢复）。
 *
 * <p>往下游请求同时写入 {@code X-Trace-Id} 与 {@code traceparent}（以本段 span 作为父 span）；
 * 响应头 {@code X-Trace-Id} 在响应提交前以 {@code set} 写入单份，避免覆盖后出现重复头或影响 WebSocket 握手。
 */
public class TraceWebFilter implements WebFilter, Ordered {

	/** 排在过滤器链最前，确保后续过滤器与异常处理日志均可读取链路编号 */
	public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 1;

	/** exchange 属性键：整段链路上下文对象 */
	public static final String ATTRIBUTE_SEGMENT = TraceSegment.class.getName() + ".segment";

	/** exchange 属性键：trace-id 字符串（读取方式见 {@link #traceIdOf}） */
	public static final String ATTRIBUTE = TraceSegment.class.getName() + ".traceId";

	private final TraceResolver resolver;

	private final Supplier<ObservationRegistry> registrySupplier;

	public TraceWebFilter(TraceResolver resolver, ObjectProvider<ObservationRegistry> registries) {
		Objects.requireNonNull(registries, "registries must not be null");
		this.resolver = resolver;
		this.registrySupplier = () -> registries.getIfAvailable();
	}

	public TraceWebFilter(TraceResolver resolver, Supplier<ObservationRegistry> registrySupplier) {
		this.resolver = resolver;
		this.registrySupplier = registrySupplier;
	}

	public TraceWebFilter(TraceResolver resolver) {
		this(resolver, () -> null);
	}

	@Override
	public int getOrder() {
		return ORDER;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		List<String> givenTraceIds = exchange.getRequest().getHeaders()
			.getOrEmpty(W3cTraceContext.HEADER_TRACE_ID);
		List<String> givenTraceparents = exchange.getRequest().getHeaders()
			.getOrEmpty(W3cTraceContext.TRACEPARENT_HEADER);
		String givenTraceparent = givenTraceparents.size() == 1 ? givenTraceparents.get(0) : null;
		TraceSegment segment = resolver.resolve(givenTraceIds, givenTraceparent);

		exchange.getAttributes().put(ATTRIBUTE_SEGMENT, segment);
		exchange.getAttributes().put(ATTRIBUTE, segment.traceId());

		ServerHttpResponse response = exchange.getResponse();
		response.beforeCommit(() -> {
			response.getHeaders().set(W3cTraceContext.HEADER_TRACE_ID, segment.traceId());
			return Mono.empty();
		});

		boolean requestNeedsRewrite = !segment.traceId().equals(
				givenTraceIds.size() == 1 ? givenTraceIds.get(0) : null)
			|| !segment.toTraceparent().equals(givenTraceparent);
		ServerWebExchange effective = exchange;
		if (requestNeedsRewrite) {
			ServerHttpRequest request = exchange.getRequest().mutate()
				.headers(headers -> {
					headers.set(W3cTraceContext.HEADER_TRACE_ID, segment.traceId());
					headers.set(W3cTraceContext.TRACEPARENT_HEADER, segment.toTraceparent());
				})
				.build();
			effective = exchange.mutate().request(request).build();
		}
		ServerWebExchange downstreamExchange = effective;

		return Mono.defer(() -> {
			Observation observation = TraceObservations.start(
				registrySupplier.get(), TraceObservations.SERVER_OBSERVATION_NAME, segment);
			Mono<Void> downstream = Mono.defer(() -> chain.filter(downstreamExchange))
				.contextWrite(context -> context
					.put(TraceSegment.class, segment)
					.put(ATTRIBUTE, segment.traceId()));
			// 透传订阅者以保留 Reactor Context 和取消信号。线程作用域仅覆盖同步调用栈。
			return Mono.<Void>fromDirect(subscriber ->
					withScopes(segment, observation, () -> downstream.subscribe(subscriber)))
				.doOnError(error -> withScopes(segment, observation, () -> observation.error(error)))
				.doFinally(signal -> observation.stop());
		});
	}

	private static void withScopes(TraceSegment segment, Observation observation, Runnable action) {
		try (MdcScope ignoredMdc = segment.applyToMdc(); Observation.Scope ignoredObservation = observation.openScope()) {
			action.run();
		}
	}

	/** 从 exchange 里取整段上下文；还没分配时返回 {@code null} */
	public static TraceSegment segmentOf(ServerWebExchange exchange) {
		Object value = exchange.getAttribute(ATTRIBUTE_SEGMENT);
		return value instanceof TraceSegment segment ? segment : null;
	}

	/** 从 exchange 读取 trace-id；未分配时返回 {@code "-"} */
	public static String traceIdOf(ServerWebExchange exchange) {
		Object value = exchange.getAttribute(ATTRIBUTE);
		return value instanceof String text ? text : "-";
	}
}
