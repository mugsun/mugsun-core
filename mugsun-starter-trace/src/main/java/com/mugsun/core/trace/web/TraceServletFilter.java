package com.mugsun.core.trace.web;

import com.mugsun.core.trace.TraceObservations;
import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Servlet 栈链路追踪过滤器：
 * 入口优先沿用合法的 32 位 {@code X-Trace-Id}（见 {@link W3cTraceContext#normalizeTraceId}），
 * 缺失或非法时依次回退至 {@code traceparent} 或生成新编号；写入 MDC 供日志与异步透传，
 * 同时将编号回写至响应头 {@code X-Trace-Id} 供前后端排障对照；{@code finally} 恢复 MDC 原值防线程复用串号。
 * 同步开启一段 Observation 供 tracing Handler 消费；出站调用由客户端拦截器从 MDC 派生子段传播。
 */
public class TraceServletFilter extends OncePerRequestFilter {

	/** 过滤器顺序（-200）：排在请求体缓存（-100）与业务鉴权/内部调用过滤器之前，确保早期日志已含 traceId */
	public static final int ORDER = -200;

	private final TraceResolver resolver;

	private final Supplier<ObservationRegistry> registrySupplier;

	public TraceServletFilter(TraceResolver resolver, ObjectProvider<ObservationRegistry> registries) {
		Objects.requireNonNull(registries, "registries must not be null");
		this.resolver = resolver;
		this.registrySupplier = () -> registries.getIfAvailable();
	}

	public TraceServletFilter(TraceResolver resolver, Supplier<ObservationRegistry> registrySupplier) {
		this.resolver = resolver;
		this.registrySupplier = registrySupplier;
	}

	public TraceServletFilter(TraceResolver resolver) {
		this(resolver, () -> null);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		TraceSegment segment = resolver.resolve(
			request.getHeader(W3cTraceContext.HEADER_TRACE_ID),
			request.getHeader(W3cTraceContext.TRACEPARENT_HEADER));
		response.setHeader(W3cTraceContext.HEADER_TRACE_ID, segment.traceId());
		Observation observation = TraceObservations.start(
			registrySupplier.get(), TraceObservations.SERVER_OBSERVATION_NAME, segment);
		try (var scope = observation.openScope(); var mdc = segment.applyToMdc()) {
			chain.doFilter(request, response);
		} catch (ServletException | IOException | RuntimeException | Error e) {
			observation.error(e);
			throw e;
		} finally {
			observation.stop();
		}
	}
}
