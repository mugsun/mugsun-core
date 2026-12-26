package com.mugsun.core.trace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证 W3C traceparent 解析/格式化与请求编号规范化规则。 */
class W3cTraceContextTest {

	private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

	private static final String SPAN_ID = "00f067aa0ba902b7";

	@Test
	void parsesAndFormatsValidTraceparent() {
		String header = W3cTraceContext.format(TRACE_ID, SPAN_ID, "01");
		assertThat(header).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");

		W3cTraceContext.Parsed parsed = W3cTraceContext.parse(header);
		assertThat(parsed).isNotNull();
		assertThat(parsed.traceId()).isEqualTo(TRACE_ID);
		assertThat(parsed.spanId()).isEqualTo(SPAN_ID);
		assertThat(parsed.flags()).isEqualTo("01");
		assertThat(parsed.sampled()).isTrue();
		assertThat(W3cTraceContext.extractTraceId(header)).isEqualTo(TRACE_ID);
		// 两参 format 默认采样标志 01
		assertThat(W3cTraceContext.format(TRACE_ID, SPAN_ID)).isEqualTo(header);
	}

	@Test
	void unsampledFlagsParseAsNotSampled() {
		W3cTraceContext.Parsed parsed = W3cTraceContext.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-00");
		assertThat(parsed).isNotNull();
		assertThat(parsed.sampled()).isFalse();
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {
		"invalid",
		"ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
		"00-00000000000000000000000000000000-00f067aa0ba902b7-01",
		"00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
		"00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
		"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-1",
		"00:4bf92f3577b34da6a3ce929d0e0e4736:00f067aa0ba902b7:01"
	})
	void rejectsMalformedAllZeroAndUppercaseTraceparent(String header) {
		assertThat(W3cTraceContext.parse(header)).isNull();
		assertThat(W3cTraceContext.extractTraceId(header)).isNull();
	}

	@Test
	void normalizeAcceptsHex32AnyCaseAndDashedUuid() {
		assertThat(W3cTraceContext.normalizeTraceId("0123456789abcdef0123456789abcdef"))
			.isEqualTo("0123456789abcdef0123456789abcdef");
		assertThat(W3cTraceContext.normalizeTraceId("0123456789ABCDEF0123456789ABCDEF"))
			.isEqualTo("0123456789abcdef0123456789abcdef");
		assertThat(W3cTraceContext.normalizeTraceId("01234567-89AB-CDEF-0123-456789ABCDEF"))
			.isEqualTo("0123456789abcdef0123456789abcdef");
		assertThat(W3cTraceContext.normalizeTraceId("ce3785a4-ee4a-48e0-9c55-2c6b405fc282"))
			.isEqualTo("ce3785a4ee4a48e09c552c6b405fc282");
		assertThat(W3cTraceContext.acceptable("01234567-89ab-cdef-0123-456789abcdef")).isTrue();
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {
		"abc-def-012",
		"evil\ninject",
		"has\u0000null",
		"中文trace",
		"a_b",
		"space id",
		"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
		"00000000000000000000000000000000",
		"0123-4567-89ab-cdef-0123-456789ab"
	})
	void normalizeRejectsEverythingElse(String value) {
		assertThat(W3cTraceContext.normalizeTraceId(value)).isNull();
		assertThat(W3cTraceContext.acceptable(value)).isFalse();
	}

	@Test
	void generatedIdsAreValidAndNeverAllZero() {
		java.util.Set<String> traceIds = new java.util.HashSet<>();
		java.util.Set<String> spanIds = new java.util.HashSet<>();
		for (int i = 0; i < 2000; i++) {
			String traceId = W3cTraceContext.newTraceId();
			String spanId = W3cTraceContext.newSpanId();
			assertThat(traceId).matches("[0-9a-f]{32}");
			assertThat(W3cTraceContext.isValidTraceId(traceId)).isTrue();
			assertThat(spanId).matches("[0-9a-f]{16}");
			assertThat(W3cTraceContext.isValidSpanId(spanId)).isTrue();
			traceIds.add(traceId);
			spanIds.add(spanId);
		}
		assertThat(traceIds).hasSize(2000);
		assertThat(spanIds).hasSize(2000);
		assertThat(W3cTraceContext.isValidTraceId("00000000000000000000000000000000")).isFalse();
		assertThat(W3cTraceContext.isValidSpanId("0000000000000000")).isFalse();
		assertThat(W3cTraceContext.isValidTraceId("4BF92F3577B34DA6A3CE929D0E0E4736")).isFalse();
		assertThat(W3cTraceContext.isValidFlags("01")).isTrue();
		assertThat(W3cTraceContext.isValidFlags("0G")).isFalse();
	}
}
