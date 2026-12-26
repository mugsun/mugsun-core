package com.mugsun.core.excel;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Excel starter 配置（前缀 {@code mugsun.excel}）。
 * <p>ExcelUtil 是静态工具类，本身不读配置；本配置只控制自动配置要不要注册 {@code ExcelUtil} Bean
 * （供偏好注入写法 {@code private final ExcelUtil excel;} 的调用方使用，静态调用方式不受开关影响）。
 */
@ConfigurationProperties(prefix = "mugsun.excel")
public class MugsunExcelProperties {

	/** 总开关，默认 {@code true}。{@code false} 时不注册 {@code ExcelUtil} Bean；静态方法 {@code ExcelUtil.read/export/...} 仍然可用。 */
	private boolean enabled = true;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}
}
