package com.mugsun.core.xss.config;

import com.mugsun.core.xss.core.XssMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * XSS 防护配置（前缀 {@code mugsun.xss}），默认关闭，按需开启。
 */
@ConfigurationProperties(prefix = "mugsun.xss")
public class XssProperties {

	/** 总开关，默认关闭 */
	private boolean enabled = false;

	/** 净化策略，默认 STRICT 剥离全部标签 */
	private XssMode mode = XssMode.STRICT;

	/** 免净化的路径 Ant 匹配模式（如内部接口、富文本回调、Swagger 文档） */
	private List<String> excludePatterns = new ArrayList<>(List.of("/inner/**", "/actuator/**", "/v3/api-docs/**"));

	/** 是否同时净化请求头（默认关闭，避免干扰 Authorization / User-Agent 等技术头） */
	private boolean cleanHeaders = false;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public XssMode getMode() {
		return mode;
	}

	public void setMode(XssMode mode) {
		this.mode = mode == null ? XssMode.STRICT : mode;
	}

	public List<String> getExcludePatterns() {
		return excludePatterns;
	}

	public void setExcludePatterns(List<String> excludePatterns) {
		this.excludePatterns = excludePatterns == null ? new ArrayList<>() : new ArrayList<>(excludePatterns);
	}

	public boolean isCleanHeaders() {
		return cleanHeaders;
	}

	public void setCleanHeaders(boolean cleanHeaders) {
		this.cleanHeaders = cleanHeaders;
	}
}
