package com.mugsun.core.trace;

import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * W3C Trace Context（{@code traceparent: 00-<traceId>-<spanId>-<flags>}）与请求编号工具。
 *
 * <ul>
 * <li>请求编号只接受 32 位十六进制（含 8-4-4-4-12 连字符 UUID 形态，统一规范为小写无连字符），
 * 其余写法一律丢弃并重新生成，防止日志/MDC 注入并确保与 {@code traceparent} 编号一致；</li>
 * <li>{@code traceparent} 只接受严格 55 字符小写十六进制形态，拒绝版本 {@code ff} 及全零 trace-id / span-id；</li>
 * <li>按 W3C 规范拒绝全零编号，生成编号时避开全零值。</li>
 * </ul>
 * 本类无状态、线程安全。
 */
public final class W3cTraceContext {

	/** 请求/响应头：服务间传递的请求编号 */
	public static final String HEADER_TRACE_ID = "X-Trace-Id";

	/** W3C Trace Context 标准请求头名 */
	public static final String TRACEPARENT_HEADER = "traceparent";

	/** MDC 键：当前 trace 编号（供日志 pattern {@code [%X{traceId}]} 与服务读取） */
	public static final String MDC_TRACE_ID = "traceId";

	/** MDC 键：当前 span 编号 */
	public static final String MDC_SPAN_ID = "spanId";

	/** MDC 键：上游父 span 编号 */
	public static final String MDC_PARENT_SPAN_ID = "parentSpanId";

	/** MDC 键：采样标志（用于格式化出站 {@code traceparent}） */
	public static final String MDC_TRACE_FLAGS = "traceFlags";

	private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";

	private static final String ZERO_SPAN_ID = "0000000000000000";

	/** 32 位十六进制（大小写不敏感） */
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
	 * 将请求编号规范化为 32 位小写十六进制：支持 32 位十六进制（大小写不敏感）与标准 8-4-4-4-12 UUID 形态；
	 * 其余非法形态及全零编号返回 {@code null}（由调用方另行生成）。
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

	/** 按 W3C 格式组装 {@code traceparent}，采样标志默认 {@code 01} */
	public static String format(String traceId, String spanId) {
		return format(traceId, spanId, "01");
	}

	/**
	 * 解析 W3C {@code traceparent} 请求头（{@code version-traceId-parentId-flags}）；
	 * 严格校验小写十六进制，格式不合规范、版本为 {@code ff} 或 trace-id / parent-id 全零时返回 {@code null}。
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

	/** 从 {@code traceparent} 提取 32 位小写 trace-id；解析失败返回 {@code null} */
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
