package com.mugsun.core.xss.web;

import com.mugsun.core.xss.core.XssSanitizer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 净化查询参数、表单参数及可选请求头的 Servlet 请求包装器。
 */
public class XssHttpServletRequestWrapper extends HttpServletRequestWrapper {

	private final XssSanitizer sanitizer;
	private final boolean cleanHeaders;

	public XssHttpServletRequestWrapper(HttpServletRequest request, XssSanitizer sanitizer, boolean cleanHeaders) {
		super(request);
		this.sanitizer = sanitizer;
		this.cleanHeaders = cleanHeaders;
	}

	@Override
	public String getParameter(String name) {
		return sanitizer.clean(super.getParameter(name));
	}

	@Override
	public String[] getParameterValues(String name) {
		String[] values = super.getParameterValues(name);
		if (values == null) {
			return null;
		}
		String[] cleaned = new String[values.length];
		for (int i = 0; i < values.length; i++) {
			cleaned[i] = sanitizer.clean(values[i]);
		}
		return cleaned;
	}

	@Override
	public Map<String, String[]> getParameterMap() {
		Map<String, String[]> raw = super.getParameterMap();
		Map<String, String[]> cleaned = new LinkedHashMap<>(raw.size());
		for (Map.Entry<String, String[]> entry : raw.entrySet()) {
			String[] values = entry.getValue();
			if (values == null) {
				cleaned.put(entry.getKey(), null);
			} else {
				String[] copy = new String[values.length];
				for (int i = 0; i < values.length; i++) {
					copy[i] = sanitizer.clean(values[i]);
				}
				cleaned.put(entry.getKey(), copy);
			}
		}
		return cleaned;
	}

	@Override
	public String getHeader(String name) {
		String value = super.getHeader(name);
		return cleanHeaders ? sanitizer.clean(value) : value;
	}
}
