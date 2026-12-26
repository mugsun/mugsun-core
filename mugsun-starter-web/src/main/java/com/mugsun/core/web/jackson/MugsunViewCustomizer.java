package com.mugsun.core.web.jackson;

/**
 * 自定义 {@link MugsunViewResolver} 扩展点：业务应用可通过注册此 Bean 补充自定义视图层级。
 */
@FunctionalInterface
public interface MugsunViewCustomizer {

	/**
	 * 自定义视图解析器配置（如注册扩展视图层级）。
	 *
	 * @param resolver 视图解析器实例
	 */
	void customize(MugsunViewResolver resolver);
}
