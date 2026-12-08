package com.mugsun.core.holidays;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 工作日与法定节假日查询服务。
 *
 * <p>判定优先级（高到低）：
 * <ol>
 *   <li>动态 {@link HolidayOverrideProvider}（如数据库管理页面配置）；</li>
 *   <li>配置文件 {@code mugsun.holidays.overrides}；</li>
 *   <li>内置中国法定节假日与调休表；</li>
 *   <li>自然周一至周五为工作日，周六周日为周末。</li>
 * </ol>
 */
public class HolidayCalendar {

	private final Map<LocalDate, DayInfo> configuredOverrides;
	private final List<HolidayOverrideProvider> dynamicProviders;

	public HolidayCalendar() {
		this(Map.of(), List.of());
	}

	public HolidayCalendar(Map<LocalDate, DayInfo> configuredOverrides, List<HolidayOverrideProvider> dynamicProviders) {
		this.configuredOverrides = configuredOverrides == null ? Map.of() : Map.copyOf(configuredOverrides);
		this.dynamicProviders = dynamicProviders == null ? List.of() : List.copyOf(dynamicProviders);
	}

	public static Map<LocalDate, DayInfo> parseOverrides(Map<String, String> raw) {
		if (raw == null || raw.isEmpty()) {
			return Map.of();
		}
		Map<LocalDate, DayInfo> parsed = new LinkedHashMap<>();
		for (Map.Entry<String, String> entry : raw.entrySet()) {
			LocalDate date = LocalDate.parse(entry.getKey().trim());
			String spec = entry.getValue() == null ? "" : entry.getValue().trim();
			int sep = spec.indexOf(':');
			DayType type = DayType.valueOf((sep >= 0 ? spec.substring(0, sep) : spec).trim().toUpperCase());
			String name = sep >= 0 ? spec.substring(sep + 1).trim() : "";
			parsed.put(date, new DayInfo(date, type, name));
		}
		return Map.copyOf(parsed);
	}

	public DayInfo dayInfo(LocalDate date) {
		Objects.requireNonNull(date, "date must not be null");
		for (HolidayOverrideProvider provider : dynamicProviders) {
			Optional<DayInfo> override = provider.findOverride(date);
			if (override != null && override.isPresent()) {
				return override.get();
			}
		}
		DayInfo configured = configuredOverrides.get(date);
		if (configured != null) {
			return configured;
		}
		DayInfo builtin = BuiltinChinaHolidays.find(date);
		if (builtin != null) {
			return builtin;
		}
		DayOfWeek dow = date.getDayOfWeek();
		boolean weekend = dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
		return new DayInfo(date, weekend ? DayType.WEEKEND : DayType.WORKDAY, "");
	}

	public boolean isWorkday(LocalDate date) {
		return dayInfo(date).isWorkday();
	}

	public boolean isHoliday(LocalDate date) {
		return dayInfo(date).isHoliday();
	}

	public boolean isMakeupWorkday(LocalDate date) {
		return dayInfo(date).isMakeupWorkday();
	}

	/** 若 {@code date} 本身是工作日则返回它自己，否则返回之后的第一个工作日 */
	public LocalDate nextWorkday(LocalDate date) {
		LocalDate cur = Objects.requireNonNull(date, "date must not be null");
		while (!isWorkday(cur)) {
			cur = cur.plusDays(1);
		}
		return cur;
	}

	/** 从 {@code start} 起顺延（正数）或前推（负数）指定个工作日（不含 {@code start} 当天） */
	public LocalDate addWorkdays(LocalDate start, int workdays) {
		LocalDate cur = Objects.requireNonNull(start, "start must not be null");
		if (workdays == 0) {
			return cur;
		}
		int step = workdays > 0 ? 1 : -1;
		int remaining = Math.abs(workdays);
		while (remaining > 0) {
			cur = cur.plusDays(step);
			if (isWorkday(cur)) {
				remaining--;
			}
		}
		return cur;
	}

	/** 统计闭区间 {@code [start, end]} 内的工作日天数（start > end 返回 0） */
	public long countWorkdays(LocalDate start, LocalDate end) {
		Objects.requireNonNull(start, "start must not be null");
		Objects.requireNonNull(end, "end must not be null");
		if (start.isAfter(end)) {
			return 0L;
		}
		long count = 0;
		LocalDate cur = start;
		while (!cur.isAfter(end)) {
			if (isWorkday(cur)) {
				count++;
			}
			cur = cur.plusDays(1);
		}
		return count;
	}
}
