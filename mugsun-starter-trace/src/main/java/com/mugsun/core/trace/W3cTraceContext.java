package com.mugsun.core.trace;

import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * W3C Trace Context（{@code traceparent: 00-<traceId>-<spanId>-<flags>}）与请求编号的统一工具。
 *
 * <p>合并自三处既有实现并收紧为同一套规则（boot 的 {@code TraceIdFilter}、网关的 {@code TraceIds}、
 * cloud-rpc 的 {@code W3cTraceContext}）：
 * <ul>
 * <li>请求编号只认 32 位十六进制（大小写、8-4-4-4-12 连字符 UUID 形态先规范成小写无连字符），
 * 其余写法一律丢弃另行生成——防日志/MDC 注入，也保证和 {@code traceparent} 里的编号是同一个数；</li>
 * <li>{@code traceparent} 只认小写十六进制的严格 55 字符形态，版本 {@code ff}、trace-id/span-id 全零都不认；</li>
 * <li>全零编号不认（W3C 禁止）：三处旧实现里只有 rpc 侧拒绝全零，现统一拒绝；</li>
 * <li>生成编号时遇全零重抽（rpc 的守卫），不发出全零号。</li>
 * </ul>
 * 本类无状态、线程安全。
 */
public final class W3cTraceContext {

	/** 请求/响应头：服务间传递的请求编号（网关、boot、各服务一直用的同一个头） */
	public static final String HEADER_TRACE_ID = "X-Trace-Id";

	/** W3C Trace Context 标准请求头名 */
	public static final String TRACEPARENT_HEADER = "traceparent";

	/** MDC 键：当前 trace 编号（日志 pattern {@code [%X{traceId}]} 与各服务读取的键，多年不变） */
	public static final String MDC_TRACE_ID = "traceId";

	/** MDC 键：当前 span 编号 */
	public static final String MDC_SPAN_ID = "spanId";

	/** MDC 键：上游父 span 编号 */
	public static final String MDC_PARENT_SPAN_ID = "parentSpanId";

	/** MDC 键：采样标志（格式化出站 traceparent 时用；旧实现只有 rpc 在出站时写死 {@code 01}） */
	public static final String MDC_TRACE_FLAGS = "traceFlags";

	private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";

	private static final String ZERO_SPAN_ID = "0000000000000000";

	/** 32 位十六进制（大小写不敏感），boot 版 TraceIdFilter 的原始口径 */
	private static final Pattern HEX32 = Pattern.compile("[0-9a-fA-F]{32}");

	/** 带连字符的 UUID 形态：8-4-4-4-12 位十六进制 */
	private static final Pattern DASHED_UUID = Pattern.compile(
		"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

	private W3cTraceContext() {
	}

	/** 解析后的 W3C 上下文：上游的 trace-id、父 span-id 与采样标志 */
	public record Parsed(String traceId, String spanId, String flags) {

		/** 采样标志最低位为 1 表示被采样 */
		public boolean sampled() {
			return (Integer.parseInt(flags, 16) & 0x01) == 0x01;
		}
	}

	/**
	 * 把请求编号规范成 32 位小写十六进制；本身是 32 位十六进制（大小写皆可）直接小写，
	 * 带连字符的 UUID 形态去连字符后小写。其余写法与全零号返回 {@code null}（由调用方另行生成）。
	 * 注意网关旧实现是「去掉所有连字符再判长度」，会放行连字符位置任意的写法；这里收紧为
	 * boot 版的严格形态，两端合入时以本规则为准。
	 */
	public static String normalizeTraceId(String value) {
		if (value == null) {
			return null;
		}
		String normalized;
		if (HEX32.matcher(value).matches()) {
			normalized = value.toLowerCase(Locale.ROOT);
		} else if (DASHED_UUID.matcher(value).matches()) {
			normalized = value.replace("-", "").toLowerCase(Locale.ROOT);
		} else {
			return null;
		}
		return ZERO_TRACE_ID.equals(normalized) ? null : normalized;
	}

	/** 客户端带来的编号能不能沿用：规范化后是非空 32 位十六进制才算 */
	public static boolean acceptable(String value) {
		return normalizeTraceId(value) != null;
	}

	/** 生成合法的 32 位小写十六进制 trace-id（只作日志关联用，不当凭据，所以用 ThreadLocalRandom） */
	public static String newTraceId() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		HexFormat hex = HexFormat.of();
		long hi = random.nextLong();
		long lo = random.nextLong();
		if (hi == 0L && lo == 0L) {
			lo = 1L;
		}
		return hex.toHexDigits(hi) + hex.toHexDigits(lo);
	}

	/** 生成合法的 16 位小写十六进制 span-id */
	public static String newSpanId() {
		long value = ThreadLocalRandom.current().nextLong();
		if (value == 0L) {
			value = 1L;
		}
		return HexFormat.of().toHexDigits(value);
	}

	/** 判断字符串是否为合法的 32 位小写十六进制 trace-id（全零不算） */
	public static boolean isValidTraceId(String value) {
		return value != null && value.length() == 32 && !ZERO_TRACE_ID.equals(value) && isLowerHex(value);
	}

	/** 判断字符串是否为合法的 2 位小写十六进制采样标志 */
	public static boolean isValidFlags(String value) {
		return value != null && value.length() == 2 && isLowerHex(value);
	}

	/** 判断字符串是否为合法的 16 位小写十六进制 span-id（全零不算） */
	public static boolean isValidSpanId(String value) {
		return value != null && value.length() == 16 && !ZERO_SPAN_ID.equals(value) && isLowerHex(value);
	}

	/** 按 W3C 格式组装 {@code traceparent} */
	public static String format(String traceId, String spanId, String flags) {
		return "00-" + traceId + "-" + spanId + "-" + flags;
	}

	/** 按 W3C 格式组装 {@code traceparent}，采样标志用 {@code 01}（rpc 版的默认形态） */
	public static String format(String traceId, String spanId) {
		return format(traceId, spanId, "01");
	}

	/**
	 * 解析 W3C {@code traceparent} 请求头（{@code version-traceId-parentId-flags}）；
	 * 格式不合规范、版本为 {@code ff}、或 trace-id / parent-id 全零时返回 {@code null}。
	 * 与网关版、rpc 版逐字同口径（含大小写敏感：大写十六进制不认）。
	 */
	public static Parsed parse(String header) {
		if (header == null || header.length() != 55) {
			return null;
		}
		if (header.charAt(2) != '-' || header.charAt(35) != '-' || header.charAt(52) != '-') {
			return null;
		}
		String version = header.substring(0, 2);
		String traceId = header.substring(3, 35);
		String spanId = header.substring(36, 52);
		String flags = header.substring(53, 55);
		if (!isLowerHex(version) || "ff".equals(version)
			|| !isLowerHex(traceId) || ZERO_TRACE_ID.equals(traceId)
			|| !isLowerHex(spanId) || ZERO_SPAN_ID.equals(spanId)
			|| !isLowerHex(flags)) {
			return null;
		}
		return new Parsed(traceId, spanId, flags);
	}

	/** 从 {@code traceparent} 里提取 32 位小写 trace-id；解析不了返回 {@code null}（网关版同名方法） */
	public static String extractTraceId(String header) {
		Parsed parsed = parse(header);
		return parsed == null ? null : parsed.traceId();
	}

	private static boolean isLowerHex(String text) {
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
				return false;
			}
		}
		return !text.isEmpty();
	}
}
