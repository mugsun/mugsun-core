package com.mugsun.core.observability.config;

import com.mugsun.core.observability.ActuatorAccessChecker;
import com.mugsun.core.observability.ActuatorAccessDecision;
import com.mugsun.core.observability.ObservabilityProperties;
import com.mugsun.core.observability.SaTokenActuatorAccessChecker;
import com.mugsun.core.observability.metrics.ObservabilityMeterBinder;
import com.mugsun.core.observability.web.ActuatorAuthFilter;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动配置：缺省注册门控链，关闭开关不注册，应用自定义鉴权实现被采用，指标标记量可绑定。
 * 测试 classpath 存在 Sa-Token，缺省应装配 {@link SaTokenActuatorAccessChecker}。
 */
class MugsunObservabilityAutoConfigurationTest {

	private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunObservabilityAutoConfiguration.class));

	@Test
	@DisplayName("缺省注册过滤器、注册 Bean 与 Sa-Token 鉴权实现，权限码默认 sys:monitor:list")
	void defaultBeans() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(ActuatorAuthFilter.class);
			assertThat(context).hasBean("mugsunActuatorAuthFilterRegistration");
			assertThat(context.getBean(ActuatorAuthFilter.class).getChecker())
					.isInstanceOf(SaTokenActuatorAccessChecker.class);
			assertThat(context.getBean(ObservabilityProperties.class).getRequiredPermission())
					.isEqualTo("sys:monitor:list");
			FilterRegistrationBean<?> registration =
					context.getBean("mugsunActuatorAuthFilterRegistration", FilterRegistrationBean.class);
			assertThat(registration.getOrder()).isEqualTo(-80);
		});
	}

	@Test
	@DisplayName("mugsun.observability.enabled=false 时不注册门控")
	void disabledByProperty() {
		runner.withPropertyValues("mugsun.observability.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(ActuatorAuthFilter.class);
			assertThat(context).doesNotHaveBean("mugsunActuatorAuthFilterRegistration");
		});
	}

	@Test
	@DisplayName("应用自定义鉴权实现优先于内置实现且真正被过滤器调用")
	void customCheckerWins() {
		runner.withUserConfiguration(CustomCheckerConfiguration.class).run(context -> {
			ActuatorAuthFilter filter = context.getBean(ActuatorAuthFilter.class);
			assertThat(filter.getChecker()).isSameAs(context.getBean(ActuatorAccessChecker.class));

			MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/metrics");
			req.setServletPath("/actuator/metrics");
			MockFilterChain chain = new MockFilterChain();
			MockHttpServletResponse resp = new MockHttpServletResponse();
			filter.doFilter(req, resp, chain);
			assertThat(resp.getStatus()).isEqualTo(200);
			assertThat(chain.getRequest()).isSameAs(req);
		});
	}

	@Configuration(proxyBeanMethods = false)
	static class CustomCheckerConfiguration {

		@Bean
		ActuatorAccessChecker customChecker() {
			return (request, permission) -> ActuatorAccessDecision.ALLOW;
		}
	}

	@Test
	@DisplayName("指标标记量 Bean 存在且能绑到注册表（不创建注册表本身）")
	void meterBinderBinds() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(MeterBinder.class);
			SimpleMeterRegistry registry = new SimpleMeterRegistry();
			try {
				context.getBean(MeterBinder.class).bindTo(registry);
				assertThat(registry.find(ObservabilityMeterBinder.GUARD_ENABLED_METRIC).gauge()).isNotNull();
				assertThat(registry.get(ObservabilityMeterBinder.GUARD_ENABLED_METRIC).gauge().value())
						.isEqualTo(1.0);
			} finally {
				registry.close();
			}
		});
	}

	@Test
	@DisplayName("非 Web 上下文中不注册 Servlet 过滤器，但属性与指标装配仍在")
	void nonWebContextSkipsFilter() {
		new org.springframework.boot.test.context.runner.ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(MugsunObservabilityAutoConfiguration.class))
				.run(context -> {
					assertThat(context).doesNotHaveBean(ActuatorAuthFilter.class);
					assertThat(context).hasSingleBean(ObservabilityProperties.class);
					assertThat(context).hasSingleBean(MeterBinder.class);
				});
	}
}
