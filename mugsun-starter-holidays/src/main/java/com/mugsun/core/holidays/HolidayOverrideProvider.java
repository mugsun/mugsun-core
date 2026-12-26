package com.mugsun.core.holidays;

import java.time.LocalDate;
import java.util.Optional;

/**
 * 动态节假日覆写扩展点：业务层可对接数据库表或配置中心实时下发未来年份或企业自定义假期，优先级高于内置日历。
 */
@FunctionalInterface
public interface HolidayOverrideProvider {

	/** 查询指定日期的自定义覆写，返回空表示沿用内置/配置日历 */
	Optional<DayInfo> findOverride(LocalDate date);
}
