package com.mugsun.core.trace;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

/**
 * 把已解析的链路片段挂到 Observation 上下文的公共动作（servlet 与 webflux 过滤器共用）。
 *
 * <p>说明边界：Observation 本身不发号——没有 tracer 时它就是个空转的记时器，trace-id 始终以
 * 本模块解析出的段为准（随 MDC 与请求头走，老口径不变）；装了 Boot 的 tracing 装配时，
 * 其 Handler 从上下文里取到段信息落成真实 span，上下文里放的东西见 {@link #start}。
 */
public final class TraceObservations {

	/** 服务端入站观察的名称（与 Spring Boot http server 观察同名风格） */
	public static final String SERVER_OBSERVATION_NAME = "http.server.request";

	/** 客户端出站观察的名称（供 http starter 等挂观察时复用同一名字） */
	public static final String CLIENT_OBSERVATION_NAME = "http.client.request";

	private TraceObservations() {
	}

	/** 不带观察注册表的调用方（本模块内部兜底）用的空注册表 */
	private static final ObservationRegistry FALLBACK = ObservationRegistry.create();

	/** 注册表兜底：给定的为 {@code null} 时用本类进程内的空注册表（行为与没有它时一样，只是多一层记时） */
	public static ObservationRegistry registryOrFallback(ObservationRegistry registry) {
		return registry == null ? FALLBACK : registry;
	}

	/**
	 * 按段起一段观察并返回未启作用域的观察对象（调用方负责在结束时 {@code stop()}，
	 * 需要当前线程可见时再 {@code openScope()}）。段本身与四个键值都放进上下文：
	 * key 为 {@link TraceSegment} 类的对象是段本体，字符串键与 MDC 键同名，方便 Handler 按名取。
	 */
	public static Observation start(ObservationRegistry registry, String name, TraceSegment segment) {
		Observation observation = Observation.createNotStarted(name, registryOrFallback(registry));
		Observation.Context context = observation.getContext();
		context.put(TraceSegment.class, segment);
		context.put(W3cTraceContext.MDC_TRACE_ID, segment.traceId());
		context.put(W3cTraceContext.MDC_SPAN_ID, segment.spanId());
		if (segment.parentSpanId() != null) {
			context.put(W3cTraceContext.MDC_PARENT_SPAN_ID, segment.parentSpanId());
		}
		context.put(W3cTraceContext.MDC_TRACE_FLAGS, segment.flags());
		return observation.start();
	}
}
