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
 * Servlet 栈链路追踪过滤器（对应 boot 版 {@code TraceIdFilter}，统一实现）：
 * 入口 {@code X-Trace-Id} 只认合法 32 位编号（见 {@link W3cTraceContext#normalizeTraceId}），
 * 没有就依次从 {@code traceparent} 取、再生成新号；写进 MDC 供日志与异步透传用，
 * 响应头 {@code X-Trace-Id} 回写同一个号供前后端排障对照；{@code finally} 恢复 MDC 原值防线程复用串号。
 * 同时起一段 Observation，把段信息放进上下文供 tracing Handler 消费。
 * 调用链里再往下游发请求时，由出站拦截器（见 mugsun-starter-http 与 rpc 的 InnerClient）从 MDC 派生子段传播。
 */
public class TraceServletFilter extends OncePerRequestFilter {

	/** 顺序与 boot 版 TraceIdFilter 一致（-200）：排在请求体缓存（-100）与内部调用过滤器（-160）之前，日志先有号 */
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
