package com.mugsun.core.xss.config;

import com.fasterxml.jackson.databind.module.SimpleModule;
import com.mugsun.core.xss.core.XssSanitizer;
import com.mugsun.core.xss.web.XssFilter;
import com.mugsun.core.xss.web.XssStringDeserializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;

/**
 * XSS 防护自动配置：默认关闭，配置 {@code mugsun.xss.enabled=true} 后启用。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "mugsun.xss", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(XssProperties.class)
public class MugsunXssAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public XssSanitizer xssSanitizer(XssProperties properties) {
		return new XssSanitizer(properties.getMode());
	}

	@Bean
	@ConditionalOnMissingBean(name = "xssFilterRegistration")
	public FilterRegistrationBean<XssFilter> xssFilterRegistration(XssProperties properties,
																   XssSanitizer sanitizer,
																   ObjectProvider<List<HandlerMapping>> mappingsProvider) {
		List<HandlerMapping> mappings = mappingsProvider.getIfAvailable(List::of);
		FilterRegistrationBean<XssFilter> reg = new FilterRegistrationBean<>(new XssFilter(properties, sanitizer, mappings));
		reg.setName("mugsunXssFilter");
		reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
		reg.addUrlPatterns("/*");
		return reg;
	}

	@Bean
	@ConditionalOnClass(SimpleModule.class)
	@ConditionalOnMissingBean(name = "mugsunXssJacksonModule")
	public SimpleModule mugsunXssJacksonModule(XssSanitizer sanitizer) {
		SimpleModule module = new SimpleModule("mugsun-xss");
		module.addDeserializer(String.class, new XssStringDeserializer(sanitizer));
		return module;
	}
}
