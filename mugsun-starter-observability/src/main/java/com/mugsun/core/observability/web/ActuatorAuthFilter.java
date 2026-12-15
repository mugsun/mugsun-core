package com.mugsun.core.observability.web;

import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.observability.ActuatorAccessChecker;
import com.mugsun.core.observability.ActuatorAccessDecision;
import com.mugsun.core.observability.DenyAllActuatorAccessChecker;
import com.mugsun.core.observability.ObservabilityProperties;
import com.mugsun.core.tool.api.ResultCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.i18n.LocaleContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;

/**
 * Actuator 端点门控：归一化路径落在根路径下默认要鉴权，仅配置的公开路径（缺省 health/info）免鉴权，其余
 * 一律 fail-closed 交给 {@link ActuatorAccessChecker} 判定，未登录回 401、无权限回 403。
 * <p>路径先经 {@link UrlPathHelper#getLookupPathForRequest} 归一（剥离 context-path、URL 解码、去掉分号矩阵参数，
 * 并跟随容器已归一的 servletPath），再做段感知匹配，与 Spring 的映射判断一致，避免按原始 URI 判断时漏拦
 * 能映射到受保护端点的路径变体（编码、双斜杠、分号参数等）。
 * <p>本过滤器由自动配置以 {@code FilterRegistrationBean} 注册（顺序 {@code -80}，排在常规业务过滤器之前），
 * 不再用组件扫描注册，引入本 starter 即生效。
 * <p>拒绝响应是过滤器自己写出的、不经过统一返回体的翻译出口，文案要先按本次请求的语言译好再写：
 * 键就是 {@link ResultCode} 的中文原文，译文由 starter-i18n 的翻译文件提供（见 {@code write}）。
 */
@Order(-80)
public class ActuatorAuthFilter extends OncePerRequestFilter {

	/** 与 Spring MVC 默认查找路径策略一致（解码 + 去分号） */
	private static final UrlPathHelper PATH_HELPER = UrlPathHelper.defaultInstance;

	private final ObservabilityProperties properties;

	private final ActuatorAccessChecker checker;

	public ActuatorAuthFilter(ObservabilityProperties properties, ActuatorAccessChecker checker) {
		this.properties = properties == null ? new ObservabilityProperties() : properties;
		this.checker = checker == null ? new DenyAllActuatorAccessChecker() : checker;
	}

	/** 不带鉴权实现时 fail-closed 全拒绝，只适合手动构造做路径判断的场景 */
	public ActuatorAuthFilter(ObservabilityProperties properties) {
		this(properties, new DenyAllActuatorAccessChecker());
	}

	/** 当前使用的鉴权实现（自动配置解析后注入；测试与排查装配时用） */
	public ActuatorAccessChecker getChecker() {
		return checker;
	}

	public ObservabilityProperties getProperties() {
		return properties;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (!isGuarded(request)) {
			chain.doFilter(request, response);
			return;
		}
		ActuatorAccessDecision decision;
		try {
			decision = checker.check(request, properties.getRequiredPermission());
		} catch (RuntimeException e) {
			// 鉴权实现自己异常也按拒绝处理，不放行、不把异常细节漏给调用方
			decision = ActuatorAccessDecision.FORBIDDEN;
		}
		if (decision == null) {
			decision = ActuatorAccessDecision.FORBIDDEN;
		}
		if (decision == ActuatorAccessDecision.ALLOW) {
			chain.doFilter(request, response);
			return;
		}
		write(request, response, decision == ActuatorAccessDecision.UNAUTHENTICATED
				? ResultCode.UNAUTHORIZED : ResultCode.FORBIDDEN);
	}

	/** 归一后落在根路径下、且不在公开清单里就算受保护 */
	boolean isGuarded(HttpServletRequest request) {
		return isGuardedPath(lookupPath(request), properties.normalizedBasePath(), properties.effectivePublicPaths());
	}

	/** 应用内查找路径：与 DispatcherServlet/HandlerMapping 使用的 UrlPathHelper 默认策略对齐 */
	static String lookupPath(HttpServletRequest request) {
		return PATH_HELPER.getLookupPathForRequest(request);
	}

	/**
	 * 段感知匹配归一后的路径：根路径及其子路径需鉴权；公开路径（精确或子路径）放行；
	 * 不误伤 {@code /actuatorx} 这类形似前缀。
	 */
	static boolean isGuardedPath(String path, String basePath, Collection<String> publicPaths) {
		if (path == null || !isUnder(path, basePath)) {
			return false;
		}
		if (publicPaths != null) {
			for (String pub : publicPaths) {
				if (pub != null && isUnder(path, pub)) {
					return false;
				}
			}
		}
		return true;
	}

	/** exact 或 prefix + "/"，避免 startsWith("/actuator") 误伤 /actuatorx */
	static boolean isUnder(String path, String prefix) {
		return path.equals(prefix) || path.startsWith(prefix + "/");
	}

	/**
	 * 写拒绝响应：状态码与文案取自 core-tool 的统一码表，文案先按本次请求的语言翻译再写。
	 * <p>不引入 JSON 库在过滤器里拼装；翻译按 {@link I18n} 的约定——拿 {@link ResultCode#getMsg()} 的中文原文当键查
	 * starter-i18n 的翻译文件，查不到原样返回中文，与原 boot 过滤器经 DirectResponse 翻译的行为一致。
	 */
	private void write(HttpServletRequest request, HttpServletResponse response, ResultCode resultCode)
			throws IOException {
		response.setStatus(resultCode == ResultCode.UNAUTHORIZED
				? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		String msg = I18n.translate(locale(request), resultCode.getMsg());
		String body = "{\"code\":" + resultCode.getCode()
				+ ",\"success\":false,\"data\":null,\"msg\":\"" + escapeJson(msg) + "\"}";
		response.getWriter().write(body);
	}

	/**
	 * 本次请求的语言：已有「当前语言」就用它（starter-i18n 的 LocaleContextFilter 排在 HIGHEST_PRECEDENCE + 5，
	 * 本过滤器顺序 {@code -80} 在其后，正常总能拿到）；没有时直接按请求头 Accept-Language 定，
	 * 与原 boot 的 DirectResponse 逻辑一致，排在哪个位置的过滤器都能用，不用关心顺序。
	 */
	private static Locale locale(HttpServletRequest request) {
		LocaleContext context = LocaleContextHolder.getLocaleContext();
		Locale current = context != null ? context.getLocale() : null;
		return current != null ? current : I18n.negotiate(request.getHeader(HttpHeaders.ACCEPT_LANGUAGE));
	}

	static String escapeJson(String text) {
		if (text == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder(text.length());
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (c < 0x20) {
						sb.append(String.format("\\u%04x", (int) c));
					} else {
						sb.append(c);
					}
				}
			}
		}
		return sb.toString();
	}
}
