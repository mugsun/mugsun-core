package com.mugsun.core.trace.web;

import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** webflux 过滤器：属性/Reactor Context 存放、下游双头传播、响应头单份写入、MDC 清理（网关版口径） */
class TraceWebFilterTest {

	private final TraceWebFilter filter = new TraceWebFilter(new TraceResolver());

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	private record Captured(ServerWebExchange exchange, TraceSegment reactorSegment, String reactorTraceId,
							String mdcDuring) {
	}

	private Captured run(MockServerWebExchange exchange) {
		AtomicReference<Captured> box = new AtomicReference<>();
		WebFilterChain chain = effective -> Mono.deferContextual(context -> {
			box.set(new Captured(effective,
				(TraceSegment) context.getOrEmpty(TraceSegment.class).orElse(null),
				(String) context.getOrEmpty(TraceWebFilter.ATTRIBUTE).orElse(null),
				MDC.get(W3cTraceContext.MDC_TRACE_ID)));
			return Mono.empty();
		});
		filter.filter(exchange, chain).block(Duration.ofSeconds(10));
		return box.get();
	}

	private MockServerWebExchange exchange(MockServerHttpRequest request) {
		return MockServerWebExchange.from(request);
	}

	@Test
	void traceparentAloneSetsTraceIdAttributeAndDownstreamHeaders() {
		MockServerWebExchange exchange = exchange(MockServerHttpRequest.get("/")
			.header(W3cTraceContext.TRACEPARENT_HEADER,
				"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
			.build());
		Captured captured = run(exchange);

		assertThat(captured).isNotNull();
		assertThat(TraceWebFilter.traceIdOf(captured.exchange()))
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		TraceSegment segment = TraceWebFilter.segmentOf(captured.exchange());
		assertThat(segment).isNotNull();
		assertThat(segment.parentSpanId()).isEqualTo("00f067aa0ba902b7");
		// 下游请求头：X-Trace-Id 同号 + traceparent 换成本段 span
		assertThat(captured.exchange().getRequest().getHeaders()
			.get(W3cTraceContext.HEADER_TRACE_ID)).containsExactly("4bf92f3577b34da6a3ce929d0e0e4736");
		W3cTraceContext.Parsed downstream = W3cTraceContext.parse(
			captured.exchange().getRequest().getHeaders().getFirst(W3cTraceContext.TRACEPARENT_HEADER));
		assertThat(downstream).isNotNull();
		assertThat(downstream.traceId()).isEqualTo(segment.traceId());
		assertThat(downstream.spanId()).isEqualTo(segment.spanId());
		// Reactor Context 里能取到整段（异步链路的权威存放）
		assertThat(captured.reactorSegment()).isEqualTo(segment);
		assertThat(captured.reactorTraceId()).isEqualTo(segment.traceId());
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isNull();
	}

	@Test
	void explicitXTraceIdWinsAndIsNormalizedDownstream() {
		MockServerWebExchange exchange = exchange(MockServerHttpRequest.get("/")
			.header(W3cTraceContext.HEADER_TRACE_ID, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
			.header(W3cTraceContext.TRACEPARENT_HEADER,
				"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
			.build());
		Captured captured = run(exchange);
		assertThat(captured.exchange().getRequest().getHeaders()
			.get(W3cTraceContext.HEADER_TRACE_ID))
			.containsExactly("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
		assertThat(TraceWebFilter.traceIdOf(captured.exchange()))
			.isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
	}

	@Test
	void generatesTraceIdWhenNothingGivenAndResponseHeaderIsCommitted() {
		MockServerWebExchange exchange = exchange(MockServerHttpRequest.get("/").build());
		Captured captured = run(exchange);
		String traceId = TraceWebFilter.traceIdOf(captured.exchange());
		assertThat(traceId).matches("[0-9a-f]{32}");
		// 模拟响应写完：beforeCommit 的写入此时生效，且只有一份
		exchange.getResponse().setComplete().block(Duration.ofSeconds(10));
		assertThat(exchange.getResponse().getHeaders().get(W3cTraceContext.HEADER_TRACE_ID))
			.containsExactly(traceId);
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isNull();
	}

	@Test
	void duplicatedTraceHeadersAreNotAdopted() {
		org.springframework.http.HttpHeaders duplicated = new org.springframework.http.HttpHeaders();
		duplicated.add(W3cTraceContext.HEADER_TRACE_ID, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
		duplicated.add(W3cTraceContext.HEADER_TRACE_ID, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
		MockServerHttpRequest request = MockServerHttpRequest.get("/").headers(duplicated).build();
		Captured captured = run(exchange(request));
		assertThat(TraceWebFilter.traceIdOf(captured.exchange()))
			.matches("[0-9a-f]{32}")
			.isNotIn("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
		assertThat(captured.exchange().getRequest().getHeaders()
			.get(W3cTraceContext.HEADER_TRACE_ID)).hasSize(1);
	}
}
