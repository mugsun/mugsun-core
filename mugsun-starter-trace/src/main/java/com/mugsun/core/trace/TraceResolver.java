package com.mugsun.core.trace;

import java.util.List;

/**
 * 入站链路片段解析器。
 *
 * <ol>
 * <li>请求头仅包含单个 {@code X-Trace-Id} 且规范化后合法时，沿用该 trace-id；</li>
 * <li>否则当 {@code traceparent} 合法时，以其 trace-id 作为本段 trace-id、以其 span-id 作为父 span；</li>
 * <li>均不可用时生成新的 trace-id。</li>
 * </ol>
 * 本段每次生成新的 span-id。采样标志优先尊重上游 {@code traceparent}，无上游时采用默认采样配置。
 */
public class TraceResolver {

	private final boolean defaultSampled;

	public TraceResolver(boolean defaultSampled) {
		this.defaultSampled = defaultSampled;
	}

	/** 默认采样（{@code true}）的解析器 */
	public TraceResolver() {
		this(true);
	}

	public boolean isDefaultSampled() {
		return defaultSampled;
	}

	/** 按上面的优先级解析一段链路上下文；参数传请求头的原始值（{@code null} 表示没带） */
	public TraceSegment resolve(String xTraceId, String traceparent) {
		return resolve(xTraceId == null ? List.of() : List.of(xTraceId), traceparent);
	}

	/** 按上面的优先级解析一段链路上下文；{@code xTraceIds} 是请求头 {@code X-Trace-Id} 的全部取值 */
	public TraceSegment resolve(List<String> xTraceIds, String traceparent) {
		W3cTraceContext.Parsed parsed = W3cTraceContext.parse(traceparent);
		String traceId = null;
		if (xTraceIds != null && xTraceIds.size() == 1) {
			traceId = W3cTraceContext.normalizeTraceId(xTraceIds.get(0));
		}
		if (traceId == null) {
			traceId = parsed != null ? parsed.traceId() : W3cTraceContext.newTraceId();
		}
		boolean sampled = parsed != null ? parsed.sampled() : defaultSampled;
		String parentSpanId = parsed != null ? parsed.spanId() : null;
		return new TraceSegment(traceId, W3cTraceContext.newSpanId(), parentSpanId, sampled ? "01" : "00", sampled);
	}
}
