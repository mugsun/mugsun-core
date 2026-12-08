package com.mugsun.core.holidays;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内置中国法定节假日与调休补班日历（2024–2026）；未收录年份自动按周六日规则降级，并可通过配置或 {@link HolidayOverrideProvider} 动态扩展。
 */
final class BuiltinChinaHolidays {

	private static final Map<LocalDate, DayInfo> ENTRIES = build();

	private BuiltinChinaHolidays() {
	}

	static DayInfo find(LocalDate date) {
		return ENTRIES.get(date);
	}

	private static Map<LocalDate, DayInfo> build() {
		Map<LocalDate, DayInfo> map = new LinkedHashMap<>();

		// 2024
		holidayRange(map, "2024-01-01", "2024-01-01", "元旦");
		makeup(map, "2024-02-04", "春节调休");
		holidayRange(map, "2024-02-10", "2024-02-17", "春节");
		makeup(map, "2024-02-18", "春节调休");
		holidayRange(map, "2024-04-04", "2024-04-06", "清明节");
		makeup(map, "2024-04-07", "清明节调休");
		makeup(map, "2024-04-28", "劳动节调休");
		holidayRange(map, "2024-05-01", "2024-05-05", "劳动节");
		makeup(map, "2024-05-11", "劳动节调休");
		holidayRange(map, "2024-06-08", "2024-06-10", "端午节");
		makeup(map, "2024-09-14", "中秋节调休");
		holidayRange(map, "2024-09-15", "2024-09-17", "中秋节");
		makeup(map, "2024-09-29", "国庆节调休");
		holidayRange(map, "2024-10-01", "2024-10-07", "国庆节");
		makeup(map, "2024-10-12", "国庆节调休");

		// 2025
		holidayRange(map, "2025-01-01", "2025-01-01", "元旦");
		makeup(map, "2025-01-26", "春节调休");
		holidayRange(map, "2025-01-28", "2025-02-04", "春节");
		makeup(map, "2025-02-08", "春节调休");
		holidayRange(map, "2025-04-04", "2025-04-06", "清明节");
		makeup(map, "2025-04-27", "劳动节调休");
		holidayRange(map, "2025-05-01", "2025-05-05", "劳动节");
		holidayRange(map, "2025-05-31", "2025-06-02", "端午节");
		makeup(map, "2025-09-28", "国庆节调休");
		holidayRange(map, "2025-10-01", "2025-10-08", "国庆节、中秋节");
		makeup(map, "2025-10-11", "国庆节调休");

		// 2026
		holidayRange(map, "2026-01-01", "2026-01-03", "元旦");
		makeup(map, "2026-01-04", "元旦调休");
		makeup(map, "2026-02-14", "春节调休");
		holidayRange(map, "2026-02-15", "2026-02-23", "春节");
		makeup(map, "2026-02-28", "春节调休");
		holidayRange(map, "2026-04-04", "2026-04-06", "清明节");
		holidayRange(map, "2026-05-01", "2026-05-05", "劳动节");
		makeup(map, "2026-05-09", "劳动节调休");
		holidayRange(map, "2026-06-19", "2026-06-21", "端午节");
		makeup(map, "2026-09-20", "国庆节调休");
		holidayRange(map, "2026-09-25", "2026-09-27", "中秋节");
		holidayRange(map, "2026-10-01", "2026-10-07", "国庆节");
		makeup(map, "2026-10-10", "国庆节调休");

		return Map.copyOf(map);
	}

	private static void holidayRange(Map<LocalDate, DayInfo> map, String start, String end, String name) {
		LocalDate cur = LocalDate.parse(start);
		LocalDate last = LocalDate.parse(end);
		while (!cur.isAfter(last)) {
			map.put(cur, new DayInfo(cur, DayType.STATUTORY_HOLIDAY, name));
			cur = cur.plusDays(1);
		}
	}

	private static void makeup(Map<LocalDate, DayInfo> map, String date, String name) {
		LocalDate d = LocalDate.parse(date);
		map.put(d, new DayInfo(d, DayType.MAKEUP_WORKDAY, name));
	}
}
