package com.mugsun.core.trace;

import org.slf4j.MDC;

import java.util.List;

/**
 * MDC 快照作用域：进入时记下四个链路键的原值，关闭时无损恢复（原值没有就删键）。
 * rpc 版 {@code W3cTraceContext.MdcScope} 的推广——它只恢复 traceId 三个键，
 * 这里多恢复采样标志键。嵌套使用安全（内层关闭先恢复到外层状态）。
 */
public record MdcScope(String prevTraceId, String prevSpanId, String prevParentSpanId, String prevTraceFlags)
	implements AutoCloseable {

	/** 链路相关的全部 MDC 键 */
	static final List<String> KEYS = List.of(
		W3cTraceContext.MDC_TRACE_ID, W3cTraceContext.MDC_SPAN_ID,
		W3cTraceContext.MDC_PARENT_SPAN_ID, W3cTraceContext.MDC_TRACE_FLAGS);

	/** 取当前线程四个链路键的快照 */
	public static MdcScope snapshot() {
		return new MdcScope(
			MDC.get(W3cTraceContext.MDC_TRACE_ID),
			MDC.get(W3cTraceContext.MDC_SPAN_ID),
			MDC.get(W3cTraceContext.MDC_PARENT_SPAN_ID),
			MDC.get(W3cTraceContext.MDC_TRACE_FLAGS));
	}

	/** 把四个键恢复到快照时的值：值是 {@code null} 就删键，否则写回 */
	public void restore() {
		restoreKey(W3cTraceContext.MDC_TRACE_ID, prevTraceId);
		restoreKey(W3cTraceContext.MDC_SPAN_ID, prevSpanId);
		restoreKey(W3cTraceContext.MDC_PARENT_SPAN_ID, prevParentSpanId);
		restoreKey(W3cTraceContext.MDC_TRACE_FLAGS, prevTraceFlags);
	}

	@Override
	public void close() {
		restore();
	}

	private static void restoreKey(String key, String value) {
		if (value == null) {
			MDC.remove(key);
		} else {
			MDC.put(key, value);
		}
	}
}
