package com.mugsun.core.trace;

import java.util.List;

/**
 * 入站链路片段的解析器：三处旧实现合并后的唯一优先级口径。
 *
 * <ol>
 * <li>请求头只有一个 {@code X-Trace-Id} 且规范化后合法 → 沿用它（boot 与网关都是此口径；
 * 网关额外要求头只出现一次，这里保持）；</li>
 * <li>否则 {@code traceparent} 合法 → 用它的 trace-id 作本段 trace-id，它的 span-id 作父 span；</li>
 * <li>都没有 → 生成新 trace-id。</li>
 * </ol>
 * 本段的 span-id 每次新生成（rpc 服务端 {@code enterServer} 的口径；boot/网关旧版根本没有 span 概念）。
 * 采样：上游 {@code traceparent} 带了就尊重它的标志；没有上游时用配置的默认采样标志
 * （rpc 旧版出站写死 {@code 01}，这里改为尊重上游+配置，见差异表）。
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
