package com.mugsun.core.observability.config;

import com.mugsun.core.observability.ActuatorAccessChecker;
import com.mugsun.core.observability.DenyAllActuatorAccessChecker;
import com.mugsun.core.observability.ObservabilityProperties;
import com.mugsun.core.observability.SaTokenActuatorAccessChecker;
import com.mugsun.core.observability.metrics.ObservabilityMeterBinder;
import com.mugsun.core.observability.web.ActuatorAuthFilter;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 可观测自动配置：引入本模块即启用 Actuator 门控（{@code mugsun.observability.enabled=false} 可关）。
 *
 * <ul>
 * <li>门控过滤器：仅 Servlet Web 应用注册；路径归一后非公开端点 fail-closed，未登录 401、无权限 403，
 * 公开路径缺省只有 {@code health}/{@code info}。</li>
 * <li>鉴权实现：应用自己注册的 {@link ActuatorAccessChecker} 优先；classpath 有 Sa-Token 时用内置的
 * Sa-Token 实现（登录 + 权限码）；两者都没有时用 {@link DenyAllActuatorAccessChecker} 全拒绝。</li>
 * <li>指标：注册一个 {@link MeterBinder} 标记量，注册表本身（Simple/Prometheus 与是否导出）仍由
 * Boot 与应用配置决定，本模块不强制创建 Prometheus 注册表；端点默认暴露面由
 * {@link ObservabilityEnvironmentPostProcessor} 收紧为 {@code health,info}。</li>
 * </ul>
 * <p>这里注册的 Bean 都可被应用覆盖：自己注册 {@code ActuatorAuthFilter} 或过滤器注册 Bean 即接管门控。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.observability", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(ObservabilityProperties.class)
public class MugsunObservabilityAutoConfiguration {

	/** classpath 上有 Sa-Token（{@code StpUtil}）时才注册其实现；没有则由过滤器 Bean 方法兜底为全拒绝 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "cn.dev33.satoken.stp.StpUtil")
	static class SaTokenAccessConfiguration {

		@Bean
		@ConditionalOnMissingBean
		ActuatorAccessChecker saTokenActuatorAccessChecker() {
			return new SaTokenActuatorAccessChecker();
		}
	}

	/** Servlet 应用才注册门控过滤器；非 Web 应用引入本模块只保留属性、指标标记与端点默认值 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	@ConditionalOnClass(OncePerRequestFilter.class)
	static class ServletObservabilityConfiguration {

		@Bean
		@ConditionalOnMissingBean
		ActuatorAuthFilter actuatorAuthFilter(ObservabilityProperties properties,
				ObjectProvider<ActuatorAccessChecker> checkerProvider) {
			ActuatorAccessChecker checker = checkerProvider.getIfAvailable(DenyAllActuatorAccessChecker::new);
			return new ActuatorAuthFilter(properties, checker);
		}

		@Bean(name = "mugsunActuatorAuthFilterRegistration")
		@ConditionalOnMissingBean(name = "mugsunActuatorAuthFilterRegistration")
		FilterRegistrationBean<ActuatorAuthFilter> mugsunActuatorAuthFilterRegistration(
				ActuatorAuthFilter actuatorAuthFilter) {
			FilterRegistrationBean<ActuatorAuthFilter> registration =
					new FilterRegistrationBean<>(actuatorAuthFilter);
			registration.setName("mugsunActuatorAuthFilter");
			registration.setOrder(-80);
			registration.addUrlPatterns("/*");
			return registration;
		}
	}

	/** 有 Micrometer 注册表类时才绑定开关量；注册表不存在时这个 Bean 无副作用 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnClass(MeterBinder.class)
	public MeterBinder observabilityMeterBinder() {
		return new ObservabilityMeterBinder();
	}
}
