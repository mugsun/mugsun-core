package com.mugsun.core.excel;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** 自动配置生效断言：ExcelUtil Bean 注册、开关关闭退让。 */
class MugsunExcelAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunExcelAutoConfiguration.class));

	@Test
	void registersExcelUtilBeanByDefault() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(ExcelUtil.class);
			assertThat(context).hasSingleBean(MugsunExcelProperties.class);
		});
	}

	@Test
	void disabledByProperty() {
		runner.withPropertyValues("mugsun.excel.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(ExcelUtil.class);
		});
	}
}
