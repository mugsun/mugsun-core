package com.mugsun.core.trace;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 优先级（X-Trace-Id → traceparent → 生成新号）与采样口径：三处旧实现的合并裁决钉死在这里 */
class TraceResolverTest {

	private static final String VALID_TRACEPARENT =
		"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

	@Test
	void xTraceIdWinsOverTraceparentAndParentSpanComesFromTraceparent() {
		TraceSegment segment = new TraceResolver()
			.resolve("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", VALID_TRACEPARENT);
		assertThat(segment.traceId()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
		assertThat(segment.parentSpanId()).isEqualTo("00f067aa0ba902b7");
		assertThat(segment.spanId()).matches("[0-9a-f]{16}").isNotEqualTo("00f067aa0ba902b7");
		assertThat(segment.sampled()).isTrue();
		assertThat(segment.flags()).isEqualTo("01");
	}

	@Test
	void traceIdFallsBackToTraceparentWhenXTraceIdIllegalOrDuplicated() {
		TraceResolver resolver = new TraceResolver();
		assertThat(resolver.resolve("not-a-number", VALID_TRACEPARENT).traceId())
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		assertThat(resolver.resolve((String) null, VALID_TRACEPARENT).traceId())
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		// 头出现两次：不认任一，由 traceparent 接管（网关版口径）
		assertThat(resolver.resolve(
				java.util.List.of("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
				VALID_TRACEPARENT).traceId())
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
	}

	@Test
	void generatesNewTraceIdWhenNothingValidIsGiven() {
		TraceSegment segment = new TraceResolver().resolve("abc-123", "garbage");
		assertThat(segment.traceId()).matches("[0-9a-f]{32}");
		assertThat(segment.parentSpanId()).isNull();
	}

	@Test
	void sampledFlagsRespectParentThenConfigDefault() {
		// 上游未采样：本段跟着未采样（rpc 旧版写死 01，这里收紧为尊重上游）
		TraceSegment fromUnsampledParent = new TraceResolver(true)
			.resolve((String) null, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00");
		assertThat(fromUnsampledParent.sampled()).isFalse();
		assertThat(fromUnsampledParent.flags()).isEqualTo("00");
		assertThat(fromUnsampledParent.toTraceparent()).endsWith("-00");

		// 没有上游：用配置默认
		assertThat(new TraceResolver(false).resolve((String) null, null).sampled()).isFalse();
		assertThat(new TraceResolver(true).resolve((String) null, null).sampled()).isTrue();
	}

	@Test
	void childTraceparentKeepsTraceIdAndUsesOwnSpanAsParent() {
		TraceSegment segment = new TraceResolver().resolve((String) null, VALID_TRACEPARENT);
		W3cTraceContext.Parsed child = W3cTraceContext.parse(segment.toTraceparent());
		assertThat(child).isNotNull();
		assertThat(child.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		assertThat(child.spanId()).isEqualTo(segment.spanId());
		assertThat(child.flags()).isEqualTo(segment.flags());
	}
}
