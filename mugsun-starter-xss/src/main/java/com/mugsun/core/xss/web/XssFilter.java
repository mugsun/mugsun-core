package com.mugsun.core.xss.web;

import com.mugsun.core.xss.annotation.XssIgnore;
import com.mugsun.core.xss.config.XssProperties;
import com.mugsun.core.xss.core.XssRequestContext;
import com.mugsun.core.xss.core.XssSanitizer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.List;

/**
 * 入站 HTTP XSS 防护过滤器：按排除路径和 {@link XssIgnore} 注解决定是否包装请求并激活 JSON 净化上下文。
 */
public class XssFilter extends OncePerRequestFilter {

	private final XssProperties properties;
	private final XssSanitizer sanitizer;
	private final List<HandlerMapping> handlerMappings;
	private final AntPathMatcher pathMatcher = new AntPathMatcher();

	public XssFilter(XssProperties properties, XssSanitizer sanitizer, List<HandlerMapping> handlerMappings) {
		this.properties = properties;
		this.sanitizer = sanitizer;
		this.handlerMappings = handlerMappings == null ? List.of() : List.copyOf(handlerMappings);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
		throws ServletException, IOException {
		if (shouldSkip(request)) {
			Boolean prev = XssRequestContext.enter(false);
			try {
				filterChain.doFilter(request, response);
			} finally {
				XssRequestContext.restore(prev);
			}
			return;
		}
		Boolean prev = XssRequestContext.enter(true);
		try {
			HttpServletRequest wrapped = new XssHttpServletRequestWrapper(request, sanitizer, properties.isCleanHeaders());
			filterChain.doFilter(wrapped, response);
		} finally {
			XssRequestContext.restore(prev);
		}
	}

	private boolean shouldSkip(HttpServletRequest request) {
		String uri = request.getRequestURI();
		String contextPath = request.getContextPath();
		if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
			uri = uri.substring(contextPath.length());
		}
		for (String pattern : properties.getExcludePatterns()) {
			if (pattern != null && !pattern.isBlank() && pathMatcher.match(pattern, uri)) {
				return true;
			}
		}
		return isHandlerIgnored(request);
	}

	private boolean isHandlerIgnored(HttpServletRequest request) {
		for (HandlerMapping mapping : handlerMappings) {
			try {
				HandlerExecutionChain chain = mapping.getHandler(request);
				if (chain != null && chain.getHandler() instanceof HandlerMethod hm) {
					return AnnotatedElementUtils.hasAnnotation(hm.getMethod(), XssIgnore.class)
						|| AnnotatedElementUtils.hasAnnotation(hm.getBeanType(), XssIgnore.class);
				}
			} catch (Exception ignored) {
				// 解析处理器异常时按不跳过处理（安全优先）
			}
		}
		return false;
	}
}
