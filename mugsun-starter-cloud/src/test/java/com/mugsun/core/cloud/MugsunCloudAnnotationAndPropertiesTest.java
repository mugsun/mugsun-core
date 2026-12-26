package com.mugsun.core.cloud;

import com.alibaba.cloud.nacos.NacosDiscoveryProperties;
import com.alibaba.cloud.nacos.NacosServiceManager;
import com.alibaba.nacos.common.utils.VersionUtils;
import com.mugsun.core.cloud.annotation.Inner;
import com.mugsun.core.cloud.annotation.MugsunCloudApplication;
import com.mugsun.core.cloud.config.MugsunCloudAutoConfiguration;
import com.mugsun.core.cloud.config.MugsunCloudProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ClassUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@link MugsunCloudApplication}、{@link Inner}、{@link MugsunCloudProperties}、
 * 自动装配登记以及 SCA 2025.1.0.0 与 Nacos 3.2.4 兼容基线。
 */
@DisplayName("Mugsun Cloud 注解、配置与 Nacos 3.2.4 兼容基线测试")
class MugsunCloudAnnotationAndPropertiesTest {

	@MugsunCloudApplication
	static class DefaultCloudApp {
	}

	@MugsunCloudApplication(feignBasePackages = {"com.example.api"}, scanBasePackages = {"com.example"})
	static class CustomCloudApp {
	}

	@Inner(allowedCallers = {"mugsun-job", "mugsun-auth"})
	static class InnerBaseEndpoint {
		public void restricted() {
		}

		@Inner(false)
		public void open() {
		}
	}

	static class InnerSubEndpoint extends InnerBaseEndpoint {
	}

	@Test
	@DisplayName("自动装配已登记至 AutoConfiguration.imports")
	void autoConfigurationRegistered() {
		assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
			.contains(MugsunCloudAutoConfiguration.class.getName());
	}

	@Test
	@DisplayName("@MugsunCloudApplication 组合了 SpringBootApplication + EnableDiscoveryClient + EnableFeignClients 且支持覆盖包路径")
	void mugsunCloudApplicationMetaAnnotations() {
		assertThat(AnnotatedElementUtils.hasAnnotation(DefaultCloudApp.class, SpringBootApplication.class)).isTrue();
		assertThat(AnnotatedElementUtils.hasAnnotation(DefaultCloudApp.class, EnableDiscoveryClient.class)).isTrue();

		EnableFeignClients defaultFeign = AnnotatedElementUtils.findMergedAnnotation(
			DefaultCloudApp.class, EnableFeignClients.class);
		assertThat(defaultFeign).isNotNull();
		assertThat(defaultFeign.basePackages()).containsExactly("com.mugsun");

		EnableFeignClients customFeign = AnnotatedElementUtils.findMergedAnnotation(
			CustomCloudApp.class, EnableFeignClients.class);
		assertThat(customFeign).isNotNull();
		assertThat(customFeign.basePackages()).containsExactly("com.example.api");

		SpringBootApplication customBoot = AnnotatedElementUtils.findMergedAnnotation(
			CustomCloudApp.class, SpringBootApplication.class);
		assertThat(customBoot).isNotNull();
		assertThat(customBoot.scanBasePackages()).containsExactly("com.example");
	}

	@Test
	@DisplayName("@Inner 支持类级继承、方法级 @Inner(false) 豁免与 allowedCallers 白名单")
	void innerAnnotationSemantics() throws NoSuchMethodException {
		Inner onClass = AnnotatedElementUtils.findMergedAnnotation(InnerSubEndpoint.class, Inner.class);
		assertThat(onClass).isNotNull();
		assertThat(onClass.value()).isTrue();
		assertThat(onClass.allowedCallers()).containsExactly("mugsun-job", "mugsun-auth");

		Inner onOpenMethod = AnnotatedElementUtils.findMergedAnnotation(
			InnerBaseEndpoint.class.getMethod("open"), Inner.class);
		assertThat(onOpenMethod).isNotNull();
		assertThat(onOpenMethod.value()).isFalse();
	}

	@Test
	@DisplayName("MugsunCloudProperties 绑定默认值与自定义配置")
	void propertiesBinding() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunCloudAutoConfiguration.class))
			.withPropertyValues(
				"mugsun.cloud.loadbalancer.prior-ip-pattern[0]=192.0.2.*",
				"mugsun.cloud.loadbalancer.prior-ip-pattern[1]=198.51.100.*",
				"mugsun.cloud.sentinel.retry-after-seconds=5")
			.run(context -> {
				assertThat(context).hasNotFailed();
				MugsunCloudProperties props = context.getBean(MugsunCloudProperties.class);
				assertThat(props.isEnabled()).isTrue();
				assertThat(props.getLoadbalancer().isPriorIpEnabled()).isTrue();
				assertThat(props.getLoadbalancer().getPriorIpPattern())
					.containsExactly("192.0.2.*", "198.51.100.*");
				assertThat(props.getSentinel().isBlockHandlerEnabled()).isTrue();
				assertThat(props.getSentinel().getRetryAfterSeconds()).isEqualTo(5);
			});
	}

	@Test
	@DisplayName("SCA 2025.1.0.0 与 Nacos 3.2.4 兼容，且类路径不含 druid 与 nacos-logback-adapter-12")
	void nacos324CompatibilityAndHygiene() {
		assertThat(VersionUtils.version).startsWith("3.2.4");

		NacosDiscoveryProperties discoveryProps = new NacosDiscoveryProperties();
		discoveryProps.setServerAddr("127.0.0.1:8848");
		NacosServiceManager manager = new NacosServiceManager();
		manager.setNacosDiscoveryProperties(discoveryProps);
		assertThat(manager.isNacosDiscoveryInfoChanged(discoveryProps)).isFalse();

		ClassLoader cl = getClass().getClassLoader();
		assertThat(ClassUtils.isPresent("com.alibaba.druid.spring.boot.autoconfigure.DruidDataSourceAutoConfigure", cl))
			.isFalse();
		assertThat(ClassUtils.isPresent("com.alibaba.nacos.client.logging.logback.LogbackNacosLogging", cl))
			.isFalse();
	}
}
