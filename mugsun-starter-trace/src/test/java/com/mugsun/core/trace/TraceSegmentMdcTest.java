package com.mugsun.core.trace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

/** MDC 注入与恢复、MDC 派生出站 traceparent：父子传播断言（rpc 版 enterServer/childTraceparentFromMdc 的统一形态） */
class TraceSegmentMdcTest {

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void applyAndRestoreRoundTripsPreviousValues() {
		MDC.put(W3cTraceContext.MDC_TRACE_ID, "prevtrace00000000000000000x");
		MDC.put("unrelated", "keep");
		TraceSegment segment = new TraceSegment(
			"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "parentspan0000001", "01", true);
		try (MdcScope ignored = segment.applyToMdc()) {
			assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo(segment.traceId());
			assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isEqualTo(segment.spanId());
			assertThat(MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID)).isEqualTo("parentspan0000001");
			assertThat(MDC.get(W3cTraceContext.MDC_TRACE_FLAGS)).isEqualTo("01");
		}
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo("prevtrace00000000000000000x");
		assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isNull();
		assertThat(MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID)).isNull();
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_FLAGS)).isNull();
		assertThat(MDC.get("unrelated")).isEqualTo("keep");
	}

	@Test
	void nestedScopesRestoreInLifoOrder() {
		TraceSegment outer = new TraceSegment(
			"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "1111111111111111", null, "01", true);
		TraceSegment inner = new TraceSegment(
			"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "2222222222222222", "1111111111111111", "00", false);
		try (MdcScope outerScope = outer.applyToMdc()) {
			try (MdcScope innerScope = inner.applyToMdc()) {
				assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo(inner.traceId());
				assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isEqualTo("2222222222222222");
			}
			assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo(outer.traceId());
			assertThat(MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID)).isNull();
		}
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isNull();
	}

	@Test
	void childTraceparentFromMdcReusesSpanAndNormalizesTraceId() {
		MDC.put(W3cTraceContext.MDC_TRACE_ID, "4BF92F35-77B3-4DA6-A3CE-929D0E0E4736");
		String child = TraceSegment.childTraceparentFromMdc();
		W3cTraceContext.Parsed parsed = W3cTraceContext.parse(child);
		assertThat(parsed).isNotNull();
		assertThat(parsed.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		assertThat(parsed.spanId()).hasSize(16);
		assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isEqualTo(parsed.spanId());
		// 同一次请求连续调用共用同一个父 span（rpc 版口径）
		assertThat(TraceSegment.childTraceparentFromMdc()).isEqualTo(child);
		assertThat(parsed.flags()).isEqualTo("01");
	}

	@Test
	void childTraceparentRespectsUnsampledFlagInMdc() {
		TraceSegment segment = new TraceSegment(
			"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, "00", false);
		try (MdcScope ignored = segment.applyToMdc()) {
			assertThat(TraceSegment.childTraceparentFromMdc())
				.isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00");
		}
	}

	@Test
	void fromMdcReturnsNullWhenTraceIdIsNotHex32() {
		assertThat(TraceSegment.fromMdc()).isNull();
		assertThat(TraceSegment.childTraceparentFromMdc()).isNull();
		MDC.put(W3cTraceContext.MDC_TRACE_ID, "abc-123");
		assertThat(TraceSegment.fromMdc()).isNull();
		assertThat(TraceSegment.childTraceparentFromMdc()).isNull();
		// 不另起一条：MDC 里的 span 也不被写
		assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isNull();
	}

	@Test
	void resolvedSegmentRoundTripsThroughMdcToChild() {
		// 父子上下文传播全链路：上游 traceparent → 本段 → MDC → 出站 child，trace-id 不变、父子 span 接续
		TraceResolver resolver = new TraceResolver();
		TraceSegment server = resolver.resolve((String) null,
			"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
		try (MdcScope ignored = server.applyToMdc()) {
			W3cTraceContext.Parsed downstream = W3cTraceContext.parse(TraceSegment.childTraceparentFromMdc());
			assertThat(downstream).isNotNull();
			assertThat(downstream.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
			assertThat(downstream.spanId()).isEqualTo(server.spanId());
			// 下游再解析一跳：父 span 续成本段 span
			TraceSegment next = resolver.resolve((String) null, TraceSegment.childTraceparentFromMdc());
			assertThat(next.traceId()).isEqualTo(server.traceId());
			assertThat(next.parentSpanId()).isEqualTo(server.spanId());
			assertThat(next.spanId()).isNotEqualTo(server.spanId());
		}
		assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isNull();
	}
}
