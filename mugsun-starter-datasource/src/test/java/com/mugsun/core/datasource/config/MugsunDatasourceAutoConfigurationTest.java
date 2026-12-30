package com.mugsun.core.datasource.config;

import com.mugsun.core.datasource.ReadOnlyReplicaAspect;
import com.mugsun.core.datasource.ReadReplicaHealthTracker;
import com.mugsun.core.datasource.ReadReplicaProperties;
import com.mugsun.core.datasource.ReplicaMetricsRegistrar;
import com.mugsun.core.datasource.WriteStickyStore;
import com.mugsun.core.datasource.WriteStickyTracker;
import com.mugsun.core.datasource.web.WriteStickyFilter;
import com.mybatisflex.core.datasource.FlexDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.external.ExternalReadService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;
import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MugsunDatasourceAutoConfiguration 自动装配、非 Servlet 隔离与多构造器守卫")
class MugsunDatasourceAutoConfigurationTest {

	private final ApplicationContextRunner nonWebRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunDatasourceAutoConfiguration.class));

	private final WebApplicationContextRunner servletRunner = new WebApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunDatasourceAutoConfiguration.class));

	@Test
	@DisplayName("已登记在 AutoConfiguration.imports 清单中")
	void registeredInAutoConfigurationImports() {
		assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
			.contains(MugsunDatasourceAutoConfiguration.class.getName());
	}

	@Test
	@DisplayName("非 Servlet 应用正常装配核心读写分离 Bean 且绝不注册 WriteStickyFilter")
	void nonWebAppRegistersCoreBeansWithoutServletFilter() {
		nonWebRunner.run(ctx -> {
			assertThat(ctx).hasNotFailed();
			assertThat(ctx).hasSingleBean(ReadReplicaProperties.class);
			assertThat(ctx).hasSingleBean(ReadReplicaHealthTracker.class);
			assertThat(ctx).hasSingleBean(ReadOnlyReplicaAspect.class);
			assertThat(ctx).hasSingleBean(WriteStickyTracker.class);
			assertThat(ctx).doesNotHaveBean(WriteStickyFilter.class);
			assertThat(ctx.getBean(ReadReplicaHealthTracker.class).isRunning()).isFalse();
		});
	}

	@Test
	@DisplayName("关闭路由不解析唯一数据源，Redis 与指标候选不唯一时跳过适配器")
	void disabledRoutingAllowsMultipleCandidatesWithoutPrimary() {
		nonWebRunner
			.withBean("poolA", DataSource.class, () -> mock(DataSource.class))
			.withBean("poolB", DataSource.class, () -> mock(DataSource.class))
			.withBean("redisA", StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
			.withBean("redisB", StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
			.withBean("metricsA", MeterRegistry.class, SimpleMeterRegistry::new)
			.withBean("metricsB", MeterRegistry.class, SimpleMeterRegistry::new)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed().hasSingleBean(ReadOnlyReplicaAspect.class)
					.hasSingleBean(ReadReplicaHealthTracker.class).hasSingleBean(WriteStickyTracker.class)
					.doesNotHaveBean(WriteStickyStore.class).doesNotHaveBean(ReplicaMetricsRegistrar.class);
				assertThat(ctx.getBean(ReadReplicaHealthTracker.class).isRunning()).isFalse();
			});
	}

	@Test
	@DisplayName("默认关闭路由时不会提前实例化延迟加载的数据源")
	void disabledRoutingDoesNotResolveLazyDataSource() {
		nonWebRunner.withBean("lazyPool", DataSource.class, () -> {
			throw new AssertionError("不应解析未启用的路由数据源");
		}, definition -> definition.setLazyInit(true)).run(ctx ->
			assertThat(ctx).hasNotFailed().hasSingleBean(ReadOnlyReplicaAspect.class)
				.hasSingleBean(ReadReplicaHealthTracker.class));
	}

	@Test
	@DisplayName("开启路由后多数据源按首选 Flex 数据源选库")
	void enabledRoutingUsesPrimaryFlexDataSource() {
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(Map.of("replica1", mock(DataSource.class)));
		nonWebRunner.withUserConfiguration(AopProxyTestConfig.class)
			.withBean("other", DataSource.class, () -> mock(DataSource.class))
			.withBean("routing", DataSource.class, () -> flex, definition -> definition.setPrimary(true))
			.withPropertyValues("mugsun.datasource.read-replica.enabled=true",
				"mugsun.datasource.read-replica.keys=replica1",
				"mugsun.datasource.read-replica.health-check-enabled=false")
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx.getBean(ExternalReadService.class).currentKey()).isEqualTo("replica1");
			});
	}

	@Test
	@DisplayName("Servlet 应用注册 WriteStickyFilter，且存在 Redis 与 Micrometer 时自动接入远端存储与指标")
	void servletAppWithRedisAndMicrometerWiresAllComponents() {
		SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
		servletRunner
			.withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
			.withBean(MeterRegistry.class, () -> meterRegistry)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(WriteStickyFilter.class);
				assertThat(ctx).hasSingleBean(WriteStickyStore.class);
				assertThat(ctx).hasSingleBean(ReplicaMetricsRegistrar.class);
				assertThat(ctx).hasSingleBean(ReadOnlyReplicaAspect.class);
				assertThat(ctx).hasSingleBean(ReadReplicaHealthTracker.class);
				assertThat(ctx).hasSingleBean(WriteStickyTracker.class);

				ReplicaMetricsRegistrar registrar = ctx.getBean(ReplicaMetricsRegistrar.class);
				registrar.register("replica-gc", () -> true, () -> 0.42);
				System.gc();
				var healthy = meterRegistry.find(ReadReplicaHealthTracker.METRIC_HEALTHY)
					.tag("key", "replica-gc").gauge();
				var lag = meterRegistry.find(ReadReplicaHealthTracker.METRIC_LAG_SECONDS)
					.tag("key", "replica-gc").gauge();
				assertThat(healthy).isNotNull();
				assertThat(healthy.value()).isEqualTo(1.0);
				assertThat(lag).isNotNull();
				assertThat(lag.value()).isEqualTo(0.42);
			});
	}

	@Test
	@DisplayName("缺少 Redis、Micrometer、HikariCP 与 Servlet 类路径时依然零异常启动并优雅回退本地粘滞")
	void bootsCleanlyWithoutOptionalRedisMicrometerHikariAndServlet() {
		nonWebRunner
			.withClassLoader(new FilteredClassLoader(
				"org.springframework.data.redis",
				"io.micrometer",
				"com.zaxxer.hikari",
				"jakarta.servlet",
				"org.springframework.web"
			))
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(ReadOnlyReplicaAspect.class);
				assertThat(ctx).hasSingleBean(ReadReplicaHealthTracker.class);
				assertThat(ctx).hasSingleBean(WriteStickyTracker.class);
				assertThat(ctx).doesNotHaveBean(WriteStickyStore.class);
				assertThat(ctx).doesNotHaveBean(ReplicaMetricsRegistrar.class);
				assertThat(ctx).doesNotHaveBean("mugsunWriteStickyFilter");

				WriteStickyTracker tracker = ctx.getBean(WriteStickyTracker.class);
				tracker.markWrite("t1", "u1");
				assertThat(tracker.isSticky("t1", "u1")).isTrue();
			});
	}

	@Test
	@DisplayName("字节码隔离守卫：除 web/ 与 Servlet 子配置外，所有类绝不引用 jakarta.servlet / spring-web / spring-http")
	void noWebReferencesOutsideWebClasses() throws Exception {
		Path classes = Path.of(MugsunDatasourceAutoConfiguration.class.getProtectionDomain()
			.getCodeSource().getLocation().toURI());
		assertThat(classes).isDirectory();

		List<String> checked = new ArrayList<>();
		List<String> offenders = new ArrayList<>();
		try (Stream<Path> files = Files.walk(classes)) {
			for (Path file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
				String name = classes.relativize(file).toString().replace(File.separatorChar, '/');
				if (name.startsWith("com/mugsun/core/datasource/web/")
					|| name.endsWith("$ServletWriteStickyConfiguration.class")) {
					continue;
				}
				checked.add(name);
				String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
				for (String forbidden : List.of("jakarta/servlet/", "org/springframework/web/",
					"org/springframework/http/")) {
					if (content.contains(forbidden)) {
						offenders.add(name + " 引用了 " + forbidden);
					}
				}
			}
		}

		assertThat(checked).contains(
			"com/mugsun/core/datasource/config/MugsunDatasourceAutoConfiguration.class",
			"com/mugsun/core/datasource/ReadOnlyReplicaAspect.class",
			"com/mugsun/core/datasource/ReadReplicaHealthTracker.class",
			"com/mugsun/core/datasource/WriteStickyTracker.class"
		);
		assertThat(offenders).isEmpty();
	}

	@Test
	@DisplayName("多构造器守卫：所有含多个构造器的 Spring Bean 类主构造器均显式标注 @Autowired")
	void multiConstructorBeansDeclareAutowiredPrimaryConstructor() {
		List<Class<?>> beanTypes = List.of(
			ReadOnlyReplicaAspect.class,
			ReadReplicaHealthTracker.class,
			WriteStickyTracker.class,
			WriteStickyFilter.class
		);
		for (Class<?> type : beanTypes) {
			Constructor<?>[] ctors = type.getDeclaredConstructors();
			if (ctors.length > 1) {
				long autowiredCount = java.util.Arrays.stream(ctors)
					.filter(c -> c.isAnnotationPresent(Autowired.class))
					.count();
				assertThat(autowiredCount)
					.as("%s 含 %d 个构造器，必须有且仅有 1 个主构造器标注 @Autowired", type.getSimpleName(), ctors.length)
					.isEqualTo(1);
			}
		}
	}

	@Test
	@DisplayName("真实 Spring AOP 代理下，第三方非 com.mugsun 包上的 @ReadOnly 方法同样自动路由至只读副本")
	void realAopProxyRoutesExternalPackageReadOnlyMethodToReplica() {
		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", mock(DataSource.class));
		dsMap.put("replica1", mock(DataSource.class));
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		nonWebRunner
			.withUserConfiguration(AopProxyTestConfig.class)
			.withBean(DataSource.class, () -> flex)
			.withPropertyValues(
				"mugsun.datasource.read-replica.enabled=true",
				"mugsun.datasource.read-replica.keys=replica1",
				"mugsun.datasource.read-replica.health-check-enabled=false"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				ExternalReadService service = ctx.getBean(ExternalReadService.class);
				assertThat(service.currentKey()).isEqualTo("replica1");
			});
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAspectJAutoProxy
	static class AopProxyTestConfig {

		@Bean
		ExternalReadService externalReadService() {
			return new ExternalReadService();
		}
	}
}
