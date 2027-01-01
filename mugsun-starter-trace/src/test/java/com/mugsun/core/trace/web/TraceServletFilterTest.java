package com.mugsun.core.trace.web;

import com.mugsun.core.trace.MdcScope;
import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Servlet 过滤器测试：编号复用/生成、响应头回写、MDC 恢复与 Observation 上下文。 */
class TraceServletFilterTest {

	private final TraceServletFilter filter = new TraceServletFilter(new TraceResolver());

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	private record Observed(String header, String mdcDuring, String spanDuring, String parentDuring, String mdcAfter) {
	}

	private Observed run(MockHttpServletRequest req) throws Exception {
		MockHttpServletResponse resp = new MockHttpServletResponse();
		AtomicReference<String> mdc = new AtomicReference<>();
		AtomicReference<String> span = new AtomicReference<>();
		AtomicReference<String> parent = new AtomicReference<>();
		FilterChain chain = (request, response) -> {
			mdc.set(MDC.get(W3cTraceContext.MDC_TRACE_ID));
			span.set(MDC.get(W3cTraceContext.MDC_SPAN_ID));
			parent.set(MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID));
		};
		filter.doFilter(req, resp, chain);
		return new Observed(resp.getHeader(W3cTraceContext.HEADER_TRACE_ID), mdc.get(), span.get(), parent.get(),
			MDC.get(W3cTraceContext.MDC_TRACE_ID));
	}

	@Test
	void legalTraceHeaderIsReusedAndMdcIsCleanedAfter() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/any");
		req.addHeader(W3cTraceContext.HEADER_TRACE_ID, "0123456789ABCDEF0123456789ABCDEF");
		Observed o = run(req);
		assertThat(o.header()).isEqualTo("0123456789abcdef0123456789abcdef");
		assertThat(o.mdcDuring()).isEqualTo(o.header());
		assertThat(o.spanDuring()).matches("[0-9a-f]{16}");
		assertThat(o.mdcAfter()).isNull();
	}

	@Test
	void traceparentIsUsedWhenTraceHeaderMissing() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/any");
		req.addHeader(W3cTraceContext.TRACEPARENT_HEADER,
			"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
		Observed o = run(req);
		assertThat(o.header()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		assertThat(o.parentDuring()).isEqualTo("00f067aa0ba902b7");
		assertThat(o.mdcAfter()).isNull();
	}

	@Test
	void illegalHeaderIsRegeneratedWithoutInjection() throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/any");
		req.addHeader(W3cTraceContext.HEADER_TRACE_ID, "evil\ninject");
		Observed o = run(req);
		assertThat(o.header()).matches("[0-9a-f]{32}").doesNotContain("\n", "\r");
		assertThat(o.mdcDuring()).isEqualTo(o.header());
		assertThat(o.mdcAfter()).isNull();
	}

	@Test
	void restoresPreviousMdcInsteadOfDeletingIt() throws Exception {
		MDC.put(W3cTraceContext.MDC_TRACE_ID, "outer-outer-outer-outer-outer1");
		TraceServletFilter f = new TraceServletFilter(new TraceResolver());
		Observed o;
		try {
			o = run(new MockHttpServletRequest("GET", "/any"));
		} finally {
			assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo("outer-outer-outer-outer-outer1");
			MDC.clear();
		}
		assertThat(o.mdcDuring()).isNotEqualTo("outer-outer-outer-outer-outer1");
	}

	@ParameterizedTest
	@EnumSource(value = DispatcherType.class, names = {"ASYNC", "ERROR"})
	void redispatchCreatesChildAcrossThreadsAndRestoresMdc(DispatcherType type) throws Exception {
		var registry = ObservationRegistry.create();
		registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
			@Override
			public boolean supportsContext(Observation.Context context) {
				return true;
			}
		});
		var scoped = new TraceServletFilter(new TraceResolver(), () -> registry);
		var request = new MockHttpServletRequest("GET", "/");
		var response = new MockHttpServletResponse();
		var initial = new AtomicReference<TraceSegment>();
		scoped.doFilter(request, response, (req, res) -> {
			initial.set(registry.getCurrentObservation().getContext().get(TraceSegment.class));
			assertThat(TraceSegment.fromMdc()).isEqualTo(initial.get());
		});
		assertThat(initial.get()).isNotNull();
		assertThat(TraceSegment.fromMdc()).isNull();
		request.setDispatcherType(type);
		if (type == DispatcherType.ERROR) {
			request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/");
		}
		response.reset();
		try (var executor = Executors.newSingleThreadExecutor()) {
			executor.submit(() -> {
				MDC.put(W3cTraceContext.MDC_TRACE_ID, "outer");
				scoped.doFilter(request, response, (req, res) -> {
					TraceSegment child = TraceSegment.fromMdc();
					assertThat(child.traceId()).isEqualTo(initial.get().traceId());
					assertThat(child.spanId()).isNotEqualTo(initial.get().spanId());
					assertThat(child.parentSpanId()).isEqualTo(initial.get().spanId());
					assertThat(child.sampled()).isEqualTo(initial.get().sampled());
					assertThat(registry.getCurrentObservation().getContext().<TraceSegment>get(TraceSegment.class))
						.isEqualTo(child);
				});
				assertThat(registry.getCurrentObservation()).isNull();
				assertThat(MDC.get(W3cTraceContext.MDC_TRACE_ID)).isEqualTo("outer");
				assertThat(MDC.get(W3cTraceContext.MDC_SPAN_ID)).isNull();
				return null;
			}).get(5, TimeUnit.SECONDS);
		}
		assertThat(response.getHeader(W3cTraceContext.HEADER_TRACE_ID)).isEqualTo(initial.get().traceId());
	}

	@ParameterizedTest
	@EnumSource(value = DispatcherType.class, names = {"REQUEST", "ASYNC", "ERROR"})
	void downstreamFailureRestoresAllMdcKeysAndClosesObservation(DispatcherType type) throws Exception {
		var registry = ObservationRegistry.create();
		var stopped = new AtomicReference<Observation.Context>();
		registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
			@Override
			public boolean supportsContext(Observation.Context context) {
				return true;
			}

			@Override
			public void onStop(Observation.Context context) {
				stopped.set(context);
			}
		});
		var scoped = new TraceServletFilter(new TraceResolver(), () -> registry);
		var request = new MockHttpServletRequest("GET", "/");
		var response = new MockHttpServletResponse();
		if (type != DispatcherType.REQUEST) {
			scoped.doFilter(request, response, (req, res) -> {});
			stopped.set(null);
		}
		request.setDispatcherType(type);
		if (type == DispatcherType.ERROR) {
			request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/");
		}
		MDC.put(W3cTraceContext.MDC_TRACE_ID, "outer");
		MDC.put(W3cTraceContext.MDC_PARENT_SPAN_ID, "parent");
		var previous = MdcScope.snapshot();
		var failure = new ServletException("chain");
		assertThatThrownBy(() -> scoped.doFilter(request, response, (req, res) -> {
			assertThat(TraceSegment.fromMdc()).isNotNull();
			assertThat(registry.getCurrentObservation()).isNotNull();
			throw failure;
		})).isSameAs(failure);
		assertThat(MdcScope.snapshot()).isEqualTo(previous);
		assertThat(registry.getCurrentObservation()).isNull();
		assertThat(stopped.get().getError()).isSameAs(failure);
	}

	@Test
	void observationContextCarriesSegmentAndStopsAfterChain() throws Exception {
		ObservationRegistry registry = ObservationRegistry.create();
		List<Observation.Context> started = new CopyOnWriteArrayList<>();
		List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
		registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
			@Override
			public void onStart(Observation.Context context) {
				started.add(context);
			}

			@Override
			public void onStop(Observation.Context context) {
				stopped.add(context);
			}

			@Override
			public boolean supportsContext(Observation.Context context) {
				return true;
			}
		});
		TraceServletFilter f = new TraceServletFilter(new TraceResolver(), () -> registry);
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/any");
		req.addHeader(W3cTraceContext.TRACEPARENT_HEADER,
			"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
		MockHttpServletResponse resp = new MockHttpServletResponse();
		f.doFilter(req, resp, (request, response) -> {
		});
		assertThat(started).hasSize(1);
		assertThat(stopped).hasSize(1);
		Observation.Context context = started.get(0);
		assertThat(context.getName()).isEqualTo("http.server.request");
		assertThat(context.<String>get(W3cTraceContext.MDC_TRACE_ID))
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
		assertThat(context.<String>get(W3cTraceContext.MDC_PARENT_SPAN_ID)).isEqualTo("00f067aa0ba902b7");
		assertThat(context.<TraceSegment>get(TraceSegment.class)).isNotNull();
		assertThat(resp.getHeader(W3cTraceContext.HEADER_TRACE_ID))
			.isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
	}
}
