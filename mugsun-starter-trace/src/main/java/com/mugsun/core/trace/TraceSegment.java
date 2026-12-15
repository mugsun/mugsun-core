package com.mugsun.core.trace;

import org.slf4j.MDC;

/**
 * 一次请求（或一次出站调用）解析定的链路片段：唯一的 trace-id、本段 span-id、上游父 span-id 与采样标志。
 *
 * <p>三处旧实现都只有 trace-id 一个数（rpc 额外有 span/父 span 的 MDC 键）；统一后每段都有自己的 span-id，
 * 出站时把本段 span-id 作父 span 写进 {@code traceparent}，下游再派生子 span，父子关系不断链。
 */
public record TraceSegment(String traceId, String spanId, String parentSpanId, String flags, boolean sampled) {

	/** 本段往下游传的 {@code traceparent}：trace-id 不变，父 span 换成本段 span-id */
	public String toTraceparent() {
		return W3cTraceContext.format(traceId, spanId, flags);
	}

	/**
	 * 把本段写进当前线程的 MDC（traceId/spanId/parentSpanId/traceFlags 四键），
	 * 返回的作用域关闭时恢复进入前的原值——比旧实现「finally 删 traceId 一个键」更严：
	 * 嵌套调用（同线程先后处理两个段）不会把外层的键删掉。
	 */
	public MdcScope applyToMdc() {
		MdcScope scope = MdcScope.snapshot();
		MDC.put(W3cTraceContext.MDC_TRACE_ID, traceId);
		MDC.put(W3cTraceContext.MDC_SPAN_ID, spanId);
		if (parentSpanId == null) {
			MDC.remove(W3cTraceContext.MDC_PARENT_SPAN_ID);
		} else {
			MDC.put(W3cTraceContext.MDC_PARENT_SPAN_ID, parentSpanId);
		}
		MDC.put(W3cTraceContext.MDC_TRACE_FLAGS, flags);
		return scope;
	}

	/**
	 * 从当前线程的 MDC 读出本段（供出站传播用）。MDC 里没有合法 trace-id 时返回 {@code null}：
	 * 不另起一条链路（rpc 版 {@code childTraceparentFromMdc} 的口径），避免同一次请求在日志里裂成两段。
	 * span-id 缺失或不合法时现造一个写回 MDC，同一次请求里连续的出站调用共用这一个父 span。
	 */
	public static TraceSegment fromMdc() {
		String traceId = W3cTraceContext.normalizeTraceId(MDC.get(W3cTraceContext.MDC_TRACE_ID));
		if (traceId == null) {
			return null;
		}
		String spanId = MDC.get(W3cTraceContext.MDC_SPAN_ID);
		if (!W3cTraceContext.isValidSpanId(spanId)) {
			spanId = W3cTraceContext.newSpanId();
			MDC.put(W3cTraceContext.MDC_SPAN_ID, spanId);
		}
		String flags = MDC.get(W3cTraceContext.MDC_TRACE_FLAGS);
		if (!W3cTraceContext.isValidFlags(flags)) {
			flags = "01";
		}
		String parentSpanId = MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID);
		if (!W3cTraceContext.isValidSpanId(parentSpanId)) {
			parentSpanId = null;
		}
		return new TraceSegment(traceId, spanId, parentSpanId, flags, (Integer.parseInt(flags, 16) & 0x01) == 0x01);
	}

	/** 生成本次出站调用的 {@code traceparent}；当前没有链路上下文时返回 {@code null}（不发这个头） */
	public static String childTraceparentFromMdc() {
		TraceSegment segment = fromMdc();
		return segment == null ? null : segment.toTraceparent();
	}
}
