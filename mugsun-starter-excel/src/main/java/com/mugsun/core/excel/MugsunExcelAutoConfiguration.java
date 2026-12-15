package com.mugsun.core.excel;

import cn.idev.excel.FastExcel;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Excel 自动配置：注册 {@code ExcelUtil} Bean（同时保留静态调用方式，两者共用同一实现）。
 * <p>字段与列的映射由行模型的 {@code @ExcelProperty} 声明（含 {@code converter} 做单列转换）；
 * 字典译名与列脱敏走 {@link ExcelRowHook} 钩子，不在 Bean 上再加一层配置。
 * {@code mugsun.excel.enabled=false} 只停 Bean 注册，不影响静态方法——停 Bean 是为了不给根本不用注入写法的应用留无用单例。
 */
@AutoConfiguration
@ConditionalOnClass({FastExcel.class, HttpServletResponse.class})
@ConditionalOnProperty(prefix = "mugsun.excel", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(MugsunExcelProperties.class)
public class MugsunExcelAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public ExcelUtil excelUtil() {
		return new ExcelUtil();
	}
}
