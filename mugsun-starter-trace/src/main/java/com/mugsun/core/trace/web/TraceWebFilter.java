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
 * WebFlux 栈链路追踪过滤器（对应网关版 {@code TraceIdFilter}，统一实现）：
 * 解析口径与 servlet 版完全一致（{@code X-Trace-Id} → {@code traceparent} → 生成），解析结果三处存放：
 * exchange 属性（网关访问日志的老取法，键名与网关版一致）、Reactor Context（异步链路的权威存放）、
 * 以及尽力而为的 MDC（订阅时写入、结束时恢复；响应式线程会跳，跨线程以 Reactor Context 为准）。
 *
 * <p>往下游的请求头写两份：{@code X-Trace-Id}（与老行为一致）与 {@code traceparent}（本段的 span 作父 span，
 * 让下游 rpc 的 W3C 传播直接接上）；响应头的 {@code X-Trace-Id} 在响应即将写出时以 {@code set} 写一份
 * （网关版口径：服务正常返回时自己带的同号头被覆盖成一份，网关自己产生的响应由这里补上；
 * 不能等写出后再改，WebSocket 握手会因此报错）。
 */
public class TraceWebFilter implements WebFilter, Ordered {

	/** 排在最前：与网关版一致，后面的过滤器与出错处理记日志时都能取到编号 */
	public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 1;

	/** exchange 属性键：整段链路上下文对象 */
	public static final String ATTRIBUTE_SEGMENT = TraceSegment.class.getName() + ".segment";

	/** exchange 属性键：trace-id 字符串（键名形态与网关版 {@code TraceIds.ATTRIBUTE} 一致，取法见 {@link #traceIdOf}） */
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

		Observation observation = TraceObservations.start(
			registrySupplier.get(), TraceObservations.SERVER_OBSERVATION_NAME, segment);
		MdcScope mdcScope = segment.applyToMdc();
		Observation.Scope scope = observation.openScope();
		Mono<Void> downstream = chain.filter(effective)
			.contextWrite(context -> context
				.put(TraceSegment.class, segment)
				.put(ATTRIBUTE, segment.traceId()))
			.doOnError(observation::error)
			.doFinally(signal -> {
				// doFinally 可能在别的线程触发：关闭方按自己线程的 MDC 处理，恢复到进入前的干净状态
				//（响应式跨线程的精确传播以 Reactor Context 为准，这里是尽力清理，避免线程复用串号）
				scope.close();
				mdcScope.close();
				observation.stop();
			});
		return downstream;
	}

	/** 从 exchange 里取整段上下文；还没分配时返回 {@code null} */
	public static TraceSegment segmentOf(ServerWebExchange exchange) {
		Object value = exchange.getAttribute(ATTRIBUTE_SEGMENT);
		return value instanceof TraceSegment segment ? segment : null;
	}

	/** 从 exchange 里取 trace-id；还没分配时返回 {@code "-"}（网关版 TraceIds.of 的口径） */
	public static String traceIdOf(ServerWebExchange exchange) {
		Object value = exchange.getAttribute(ATTRIBUTE);
		return value instanceof String text ? text : "-";
	}
}
