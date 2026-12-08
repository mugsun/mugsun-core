package com.mugsun.core.holidays;

/**
 * 日期类型。
 */
public enum DayType {
	/** 正常工作日（周一至周五且非法定假日） */
	WORKDAY(true),
	/** 正常周末（周六周日且非调休上班日） */
	WEEKEND(false),
	/** 法定节假日 */
	STATUTORY_HOLIDAY(false),
	/** 调休补班工作日 */
	MAKEUP_WORKDAY(true);

	private final boolean workday;

	DayType(boolean workday) {
		this.workday = workday;
	}

	public boolean isWorkday() {
		return workday;
	}
}
