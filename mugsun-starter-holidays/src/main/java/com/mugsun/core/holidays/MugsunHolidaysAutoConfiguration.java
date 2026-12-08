package com.mugsun.core.holidays;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 节假日日历自动配置（默认开启，可通过 {@code mugsun.holidays.enabled=false} 关闭）。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.holidays", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(HolidayProperties.class)
public class MugsunHolidaysAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public HolidayCalendar holidayCalendar(HolidayProperties properties,
										   ObjectProvider<HolidayOverrideProvider> providers) {
		return new HolidayCalendar(
			HolidayCalendar.parseOverrides(properties.getOverrides()),
			providers.orderedStream().toList());
	}
}
