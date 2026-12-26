package com.mugsun.core.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 可观测配置（前缀 {@code mugsun.observability}）。
 * <p>门控语义：归一化路径落在 Actuator 根路径下默认都要鉴权，只有 {@link #getPublicPaths()} 里的公开路径
 * （缺省仅 {@code health}/{@code info} 及其子路径，供部署探活）免鉴权。将来往暴露列表里追加 {@code env}、
 * {@code heapdump} 等敏感端点也不会裸奔——未登录直接拒绝，这就是 fail-closed。
 */
@ConfigurationProperties(prefix = "mugsun.observability")
public class ObservabilityProperties {

	/** 总开关，默认开启：关闭后不注册门控过滤器，也不注入端点暴露默认值 */
	private boolean enabled = true;

	/** Actuator 根路径，与 {@code management.endpoints.web.base-path} 保持一致即可（默认 {@code /actuator}） */
	private String actuatorBasePath = "/actuator";

	/**
	 * 免鉴权公开路径（完整应用内路径）。留空时按根路径推导：{@code <根>/health}、{@code <根>/info}（含子路径）；
	 * 显式配置后以配置为准，不再自动推导。
	 */
	private List<String> publicPaths = new ArrayList<>();

	/** 访问受保护端点所需的权限码；没有鉴权实现做权限校验时可留空，表示只校验登录 */
	private String requiredPermission = "sys:monitor:list";

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getActuatorBasePath() {
		return actuatorBasePath;
	}

	public void setActuatorBasePath(String actuatorBasePath) {
		this.actuatorBasePath = actuatorBasePath;
	}

	public List<String> getPublicPaths() {
		return publicPaths;
	}

	public void setPublicPaths(List<String> publicPaths) {
		this.publicPaths = publicPaths == null ? new ArrayList<>() : new ArrayList<>(publicPaths);
	}

	public String getRequiredPermission() {
		return requiredPermission;
	}

	public void setRequiredPermission(String requiredPermission) {
		this.requiredPermission = requiredPermission;
	}

	/** 归一后的 Actuator 根路径：保证以 {@code /} 开头且不以 {@code /} 结尾 */
	public String normalizedBasePath() {
		return normalize(actuatorBasePath);
	}

	/** 实际生效的公开路径（已归一）：未配置时由根路径推导 health/info */
	public List<String> effectivePublicPaths() {
		if (publicPaths == null || publicPaths.isEmpty()) {
			String base = normalizedBasePath();
			return List.of(base + "/health", base + "/info");
		}
		List<String> result = new ArrayList<>(publicPaths.size());
		for (String path : publicPaths) {
			if (path != null && !path.isBlank()) {
				result.add(normalize(path));
			}
		}
		return result.isEmpty() ? List.of(normalizedBasePath() + "/health", normalizedBasePath() + "/info") : result;
	}

	/** 路径归一：去空白、补首斜杠、去尾斜杠（根路径 {@code /} 本身除外） */
	static String normalize(String path) {
		if (path == null || path.isBlank()) {
			return "/actuator";
		}
		String p = path.trim();
		if (!p.startsWith("/")) {
			p = "/" + p;
		}
		while (p.length() > 1 && p.endsWith("/")) {
			p = p.substring(0, p.length() - 1);
		}
		return p;
	}
}
