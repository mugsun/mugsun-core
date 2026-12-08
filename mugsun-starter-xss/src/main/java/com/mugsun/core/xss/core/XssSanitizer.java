package com.mugsun.core.xss.core;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Entities;
import org.jsoup.safety.Safelist;
import org.springframework.web.util.HtmlUtils;

import java.util.Objects;

/**
 * 原生 Jsoup XSS 净化器：不修改任何第三方类字节码，保留正常中文与符号不被误转义。
 */
public class XssSanitizer {

	private static final Document.OutputSettings NO_PRETTY = new Document.OutputSettings()
		.prettyPrint(false)
		.escapeMode(Entities.EscapeMode.xhtml);

	private final XssMode mode;
	private final Safelist relaxedSafelist;

	public XssSanitizer(XssMode mode) {
		this.mode = Objects.requireNonNull(mode, "mode must not be null");
		this.relaxedSafelist = Safelist.relaxed()
			.addAttributes(":all", "class", "style")
			.addProtocols("a", "href", "http", "https", "mailto")
			.addProtocols("img", "src", "http", "https");
	}

	public XssMode mode() {
		return mode;
	}

	public String clean(String input) {
		if (input == null || input.isEmpty()) {
			return input;
		}
		return switch (mode) {
			case ESCAPE -> HtmlUtils.htmlEscape(input);
			case RELAXED -> Jsoup.clean(input, "", relaxedSafelist, NO_PRETTY);
			case STRICT -> cleanStrict(input);
		};
	}

	/**
	 * 严格模式：不含标签尖括号时直接原样放行（保护 JSON 字符串、算式与引号不被 HTML 实体化）；
	 * 含潜在标签时用 Jsoup {@link Safelist#none()} 剥离全部标签并还原常见安全字符。
	 */
	private static String cleanStrict(String input) {
		if (input.indexOf('<') < 0 && input.indexOf('>') < 0) {
			return input;
		}
		String stripped = Jsoup.clean(input, "", Safelist.none(), NO_PRETTY);
		return Entities.unescape(stripped);
	}
}
