package com.mugsun.core.observability.logging;

import java.util.regex.Pattern;

/**
 * 日志凭证兜底脱敏：每一行日志写出去之前先经 {@link #mask} 扫描，将识别出的凭证替换为 {@code ***}。
 * <p>识别规则按形状匹配，不依赖日志来源类：
 * <ul>
 * <li>Nacos 访问令牌（{@code accessToken=...}）：Nacos 客户端请求失败时会整包打印请求头；</li>
 * <li>标准 JWT（三段 base64url，前两段均以 {@code eyJ} 开头）：覆盖 Nacos 令牌、Bearer 令牌等任意写法；</li>
 * <li>URL 查询串中的登录令牌（{@code ?token=...} / {@code &token=...}）：覆盖 WebSocket 查询串令牌；</li>
 * <li>口令参数（{@code password=} / {@code Password=} / {@code PASSWORD=}）：整值遮蔽，含逗号与括号。</li>
 * </ul>
 * 本类仅作出口兜底，业务代码仍不得主动将口令、密钥、令牌和签名写入日志。
 */
public final class LogSecrets {

	/** 脱敏替换占位符 */
	public static final String MASK = "***";

	/** Nacos 客户端请求头：{@code headers={accessToken=..., app=unknown}} */
	private static final Pattern NACOS_ACCESS_TOKEN = Pattern.compile("(accessToken=)[^,}\\s]+");

	/** URL 查询串中的令牌：{@code /ws/message?token=...} */
	private static final Pattern TOKEN_IN_QUERY = Pattern.compile("([?&]token=)[^&\\s\"'<>]+");

	/**
	 * 口令：{@code password=...}，允许前缀（{@code NACOS_PASSWORD=}、{@code oldPassword=}），
	 * 值覆盖至空白或 {@code &} 为止（宁可多盖标点也不泄漏后半截口令）。
	 */
	private static final Pattern PASSWORD = Pattern.compile("((?:[Pp]assword|PASSWORD)=)[^\\s&]+");

	/**
	 * JWT：三段 base64url，头和载荷均为 JSON 对象（均以 {@code eyJ} 开头），
	 * 避免误伤包含 {@code eyJ} 与两个点号的 Java 全限定类名。
	 */
	private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

	private LogSecrets() {
	}

	/**
	 * 将一行日志（含异常堆栈）中识别出的凭证替换为 {@link #MASK}。
	 * 无相关特征子串时直接快速返回，不触发正则引擎。
	 *
	 * @param text 原始日志文本，可为 {@code null}
	 * @return 脱敏后的日志文本；输入为 {@code null} 时原样返回 {@code null}
	 */
	public static String mask(String text) {
		if (text == null || !mayHoldSecret(text)) {
			return text;
		}
		String masked = NACOS_ACCESS_TOKEN.matcher(text).replaceAll("$1" + MASK);
		masked = TOKEN_IN_QUERY.matcher(masked).replaceAll("$1" + MASK);
		masked = PASSWORD.matcher(masked).replaceAll("$1" + MASK);
		return JWT.matcher(masked).replaceAll(MASK);
	}

	private static boolean mayHoldSecret(String text) {
		return text.contains("oken=") || text.contains("assword=") || text.contains("PASSWORD=")
				|| text.contains("eyJ");
	}
}
