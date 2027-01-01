package com.mugsun.core.trace.config;

import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.client.TracePropagationClientInterceptor;
import com.mugsun.core.trace.web.TraceServletFilter;
import com.mugsun.core.trace.web.TraceWebFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 双栈装配分工、总开关与 OTLP 默认关：装配条件钉死在这里（照 i18n starter 的装配测试形态） */
class TraceAutoConfigurationTest {

	private final ApplicationContextRunner baseRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class));

	@Test
	void startsWithoutSpringWeb() {
		baseRunner.withClassLoader(new FilteredClassLoader("org.springframework.http", "org.springframework.web",
				"jakarta.servlet"))
			.run(context -> {
				assertThat(context).hasNotFailed().hasSingleBean(TraceResolver.class);
				assertThat(context).doesNotHaveBean("mugsunTracePropagationInterceptor");
			});
	}

	@Test
	void nonWebClientStillPropagatesTracesWithoutServletOrWebFlux() {
		baseRunner.withClassLoader(new FilteredClassLoader("jakarta.servlet", "org.springframework.web.servlet",
				"org.springframework.web.reactive"))
			.run(context -> {
				assertThat(context).hasNotFailed().hasSingleBean(TracePropagationClientInterceptor.class);
				assertThat(context).doesNotHaveBean("mugsunTraceServletFilter").doesNotHaveBean("mugsunTraceWebFilter");
			});
	}

	@Test
	void servletAppRegistersServletFilterOnly() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class))
			.run(context -> {
				assertThat(context).hasSingleBean(TraceServletFilter.class);
				var filter = context.getBean(TraceServletFilter.class);
				assertThat(filter.getOrder()).isEqualTo(-200);
				FilterRegistrationBean<?> registration = context.getBean(FilterRegistrationBean.class);
				assertThat(registration.getFilter()).isSameAs(filter);
				assertThat(registration.getOrder()).isEqualTo(-200);
				var servlet = mock(ServletContext.class);
				var mapping = mock(FilterRegistration.Dynamic.class);
				when(servlet.addFilter(anyString(), eq(filter))).thenReturn(mapping);
				registration.onStartup(servlet);
				verify(mapping).setAsyncSupported(true);
				verify(mapping).addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC,
					DispatcherType.ERROR), false, "/*");
				assertThat(context).doesNotHaveBean(TraceWebFilter.class);
				assertThat(context).hasSingleBean(TraceResolver.class);
				assertThat(context).hasSingleBean(TracePropagationClientInterceptor.class);
			});
	}

	@Test
	void reactiveAppRegistersWebFilterOnly() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class))
			.run(context -> {
				assertThat(context).hasSingleBean(TraceWebFilter.class);
				assertThat(context).doesNotHaveBean(TraceServletFilter.class);
			});
	}

	@Test
	void disabledRegistersNothing() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class))
			.withPropertyValues("mugsun.trace.enabled=false")
			.run(context -> {
				assertThat(context).doesNotHaveBean(TraceServletFilter.class);
				assertThat(context).doesNotHaveBean(TraceResolver.class);
				assertThat(context).doesNotHaveBean(TracePropagationClientInterceptor.class);
			});
	}

	@Test
	void otlpIsOffByDefaultAndSamplingConfigFlowsToResolver() {
		baseRunner.withPropertyValues("mugsun.trace.sampled=false")
			.run(context -> {
				assertThat(context).hasSingleBean(TraceResolver.class);
				assertThat(context.getBean(TraceResolver.class).isDefaultSampled()).isFalse();
				// OTLP 没开：不建 tracer / 不建导出器提供方（类在测试类路径上，是开关关着）
				assertThat(context).doesNotHaveBean("mugsunOtlpSdkTracerProvider");
				assertThat(context).doesNotHaveBean("mugsunOtlpTracer");
				assertThat(context).doesNotHaveBean("mugsunTraceOtlpObservationHandler");
			});
	}
}
