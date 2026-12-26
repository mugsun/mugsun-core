package com.mugsun.core.trace;

import org.slf4j.MDC;

/**
 * 一次请求（或一次出站调用）解析得到的链路片段：唯一 trace-id、本段 span-id、上游父 span-id 与采样标志。
 *
 * <p>每段链路持有独立的 span-id；出站时将本段 span-id 作为父 span 写入 {@code traceparent}，
 * 下游据此派生子 span，保持父子调用关系完整。
 */
public record TraceSegment(String traceId, String spanId, String parentSpanId, String flags, boolean sampled) {

	/** 本段往下游传的 {@code traceparent}：trace-id 不变，父 span 换成本段 span-id */
	public String toTraceparent() {
		return W3cTraceContext.format(traceId, spanId, flags);
	}

	/**
	 * 将本段写入当前线程 MDC（traceId / spanId / parentSpanId / traceFlags 四键），
	 * 返回的作用域在关闭时按快照恢复进入前的原值，确保同线程嵌套调用不误删外层上下文。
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
	 * 从当前线程 MDC 读取本段（供出站传播使用）。MDC 中无合法 trace-id 时返回 {@code null}，
	 * 不另起新链路，避免同一次请求在日志中分裂。
	 * span-id 缺失或不合法时即刻生成并写回 MDC，同一次请求中的连续出站调用共用同一个父 span。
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
