package com.mugsun.core.xss.core;

/**
 * XSS 净化策略。
 */
public enum XssMode {
	/** 严格模式：清除全部 HTML 标签与脚本，只保留纯文本 */
	STRICT,
	/** 宽松富文本模式：保留安全排版标签（Jsoup relaxed 白名单），移除脚本与危险属性 */
	RELAXED,
	/** 转义模式：将 {@code < > & " '} 等 HTML 特殊字符转义为安全实体 */
	ESCAPE
}
