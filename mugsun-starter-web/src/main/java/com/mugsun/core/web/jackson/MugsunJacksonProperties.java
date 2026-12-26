package com.mugsun.core.web.jackson;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Jackson 3 序列化管线与 {@link MugsunView} 视图过滤配置。
 */
@ConfigurationProperties("mugsun.jackson")
public class MugsunJacksonProperties {

	/** 启动期是否执行 {@link SerializationPipelineVerifier} 序列化管线契约校验 */
	private boolean pipelineCheck = true;

	/** {@link MugsunView} 视图解析配置 */
	private View view = new View();

	public boolean isPipelineCheck() {
		return pipelineCheck;
	}

	public void setPipelineCheck(boolean pipelineCheck) {
		this.pipelineCheck = pipelineCheck;
	}

	public View getView() {
		return view;
	}

	public void setView(View view) {
		this.view = view == null ? new View() : view;
	}

	public static class View {

		/** 动态模式下无法匹配角色时的降级视图（最小权限原则默认 summary） */
		private String defaultView = "summary";

		/** 角色编码（不区分大小写）→ 视图名称（summary / detail / admin / superadmin 或自定义视图名） */
		private Map<String, String> roleMapping = new LinkedHashMap<>();

		public String getDefaultView() {
			return defaultView;
		}

		public void setDefaultView(String defaultView) {
			this.defaultView = defaultView;
		}

		public Map<String, String> getRoleMapping() {
			return roleMapping;
		}

		public void setRoleMapping(Map<String, String> roleMapping) {
			this.roleMapping = roleMapping == null ? new LinkedHashMap<>() : roleMapping;
		}
	}
}
