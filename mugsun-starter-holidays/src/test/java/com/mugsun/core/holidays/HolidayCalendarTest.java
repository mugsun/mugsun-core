package com.mugsun.core.holidays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("节假日与工作日历 starter 测试")
class HolidayCalendarTest {

	@Test
	@DisplayName("内置 2025-2026 法定节假日与调休补班识别及工作日计算")
	void builtinHolidaysAndWorkdayMath() {
		HolidayCalendar cal = new HolidayCalendar();

		// 2026 元旦 1/1-1/3 放假，1/4 周日调休上班
		assertThat(cal.isHoliday(LocalDate.of(2026, 1, 1))).isTrue();
		assertThat(cal.isWorkday(LocalDate.of(2026, 1, 1))).isFalse();
		assertThat(cal.dayInfo(LocalDate.of(2026, 1, 1)).name()).isEqualTo("元旦");

		assertThat(cal.isMakeupWorkday(LocalDate.of(2026, 1, 4))).isTrue();
		assertThat(cal.isWorkday(LocalDate.of(2026, 1, 4))).isTrue();
		assertThat(cal.nextWorkday(LocalDate.of(2026, 1, 1))).isEqualTo(LocalDate.of(2026, 1, 4));

		// 2026-09-30 顺延 1 个工作日跳过国庆 10/1-10/7 -> 2026-10-08
		assertThat(cal.addWorkdays(LocalDate.of(2026, 9, 30), 1)).isEqualTo(LocalDate.of(2026, 10, 8));
		// 2026-10-01..2026-10-10 共 3 个工作日（10/8, 10/9, 10/10 调休）
		assertThat(cal.countWorkdays(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 10))).isEqualTo(3);

		// 未收录的 2028 年自然降级为周一至周五
		assertThat(cal.isWorkday(LocalDate.of(2028, 3, 6))).isTrue();  // Monday
		assertThat(cal.isWorkday(LocalDate.of(2028, 3, 5))).isFalse(); // Sunday
	}

	@Test
	@DisplayName("动态 SPI 优先级 > YAML 配置覆写 > 内置日历")
	void overridePrecedenceAndAutoConfiguration() {
		ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunHolidaysAutoConfiguration.class));

		runner.withPropertyValues(
				"mugsun.holidays.overrides.2027-01-01=STATUTORY_HOLIDAY:2027元旦",
				"mugsun.holidays.overrides.2026-05-06=STATUTORY_HOLIDAY:公司司庆")
			.withBean(HolidayOverrideProvider.class, () -> date ->
				date.equals(LocalDate.of(2026, 5, 6))
					? Optional.of(new DayInfo(date, DayType.WORKDAY, "动态覆写取消司庆"))
					: Optional.empty())
			.run(ctx -> {
				HolidayCalendar cal = ctx.getBean(HolidayCalendar.class);
				assertThat(cal.isHoliday(LocalDate.of(2027, 1, 1))).isTrue();
				assertThat(cal.dayInfo(LocalDate.of(2027, 1, 1)).name()).isEqualTo("2027元旦");
				assertThat(cal.isWorkday(LocalDate.of(2026, 5, 6))).isTrue();
				assertThat(cal.dayInfo(LocalDate.of(2026, 5, 6)).name()).isEqualTo("动态覆写取消司庆");
			});
	}
}
