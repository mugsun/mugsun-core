package com.mugsun.core.holidays;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 节假日配置（前缀 {@code mugsun.holidays}）：纯内存无外部依赖，默认启用；
 * 可在 YAML 中通过 {@code mugsun.holidays.overrides} 追加未来年份或企业假期，格式如 {@code 2027-01-01: "STATUTORY_HOLIDAY:元旦"}。
 */
@ConfigurationProperties(prefix = "mugsun.holidays")
public class HolidayProperties {

	/** 总开关，默认开启（无任何外部 IO 与第三方依赖） */
	private boolean enabled = true;

	/**
	 * 自定义日期覆写，键为 {@code yyyy-MM-dd}，值为 {@code DayType} 或 {@code DayType:名称}，
	 * 例如 {@code "STATUTORY_HOLIDAY:公司司庆日"} 或 {@code "MAKEUP_WORKDAY:调休补班"}。
	 */
	private Map<String, String> overrides = new LinkedHashMap<>();

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public Map<String, String> getOverrides() {
		return overrides;
	}

	public void setOverrides(Map<String, String> overrides) {
		this.overrides = overrides == null ? new LinkedHashMap<>() : new LinkedHashMap<>(overrides);
	}
}
