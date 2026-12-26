package com.mugsun.core.holidays;

import java.time.LocalDate;
import java.util.Objects;

/**
 * 单日日历信息。
 *
 * @param date 日期
 * @param type 日期类型
 * @param name 节假日或调休说明（普通工作日/周末为空串）
 */
public record DayInfo(LocalDate date, DayType type, String name) {

	public DayInfo {
		Objects.requireNonNull(date, "date must not be null");
		Objects.requireNonNull(type, "type must not be null");
		name = name == null ? "" : name;
	}

	public boolean isWorkday() {
		return type.isWorkday();
	}

	public boolean isHoliday() {
		return type == DayType.STATUTORY_HOLIDAY;
	}

	public boolean isMakeupWorkday() {
		return type == DayType.MAKEUP_WORKDAY;
	}
}
