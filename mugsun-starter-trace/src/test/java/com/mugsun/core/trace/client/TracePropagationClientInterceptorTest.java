package com.mugsun.core.trace.client;

import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** 出站传播：从 MDC 派生子段写双头（rpc InnerClient 出站口径）；没上下文不写；显式 traceparent 不覆盖 */
class TracePropagationClientInterceptorTest {

	private final TracePropagationClientInterceptor interceptor = new TracePropagationClientInterceptor();

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	private HttpHeaders run(HttpHeaders preset) throws Exception {
		MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, java.net.URI.create("http://x/"));
		request.getHeaders().addAll(preset);
		ClientHttpRequestExecution execution = (req, body) -> new MockClientHttpResponse(new byte[0], 200);
		ClientHttpResponse response = interceptor.intercept(request, new byte[0], execution);
		assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
		return request.getHeaders();
	}

	@Test
	void writesBothHeadersFromMdcSegment() throws Exception {
		TraceSegment segment = new TraceSegment(
			"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "parentspan00000001", "01", true);
		try (var scope = segment.applyToMdc()) {
			HttpHeaders headers = run(new HttpHeaders());
			assertThat(headers.get(W3cTraceContext.HEADER_TRACE_ID))
				.containsExactly("4bf92f3577b34da6a3ce929d0e0e4736");
			assertThat(headers.get(W3cTraceContext.TRACEPARENT_HEADER))
				.containsExactly("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
		}
	}

	@Test
	void writesNothingWithoutMdcContext() throws Exception {
		HttpHeaders headers = run(new HttpHeaders());
		assertThat(headers.get(W3cTraceContext.HEADER_TRACE_ID)).isNull();
		assertThat(headers.get(W3cTraceContext.TRACEPARENT_HEADER)).isNull();
	}

	@Test
	void doesNotOverwriteExplicitTraceparent() throws Exception {
		TraceSegment segment = new TraceSegment(
			"4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", null, "01", true);
		HttpHeaders preset = new HttpHeaders();
		preset.set(W3cTraceContext.TRACEPARENT_HEADER,
			"00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01");
		try (var scope = segment.applyToMdc()) {
			HttpHeaders headers = run(preset);
			assertThat(headers.get(W3cTraceContext.TRACEPARENT_HEADER))
				.containsExactly("00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01");
			assertThat(headers.get(W3cTraceContext.HEADER_TRACE_ID))
				.containsExactly("4bf92f3577b34da6a3ce929d0e0e4736");
		}
	}
}
