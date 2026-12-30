package com.mugsun.core.datasource.config;

import com.mugsun.core.datasource.ReadOnlyReplicaAspect;
import com.mugsun.core.datasource.ReadReplicaHealthTracker;
import com.mugsun.core.datasource.ReadReplicaProperties;
import com.mugsun.core.datasource.RedisWriteStickyStore;
import com.mugsun.core.datasource.ReplicaMetricsRegistrar;
import com.mugsun.core.datasource.TenantDataSourceResolver;
import com.mugsun.core.datasource.WriteStickyActorResolver;
import com.mugsun.core.datasource.WriteStickyStore;
import com.mugsun.core.datasource.WriteStickyTracker;
import com.mugsun.core.datasource.web.WriteStickyFilter;
import com.mybatisflex.core.datasource.FlexDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;
import java.util.function.DoubleSupplier;

/**
 * 读写分离底座自动装配（默认关闭路由开关 {@code mugsun.datasource.read-replica.enabled=false}，零后台线程开销）：
 * <ul>
 *   <li>始终装配 {@link ReadReplicaHealthTracker}、{@link ReadOnlyReplicaAspect} 与 {@link WriteStickyTracker}，
 *       所有 Bean 均支持 {@code @ConditionalOnMissingBean} 覆盖；</li>
 *   <li>存在 Redis 时自动装配 {@link RedisWriteStickyStore}，缺失时自动降级本地有界 TTL 缓存；</li>
 *   <li>存在 Micrometer {@code MeterRegistry} 时自动暴露副本健康度与复制延迟指标；</li>
 *   <li>仅在 Servlet Web 应用中注册 {@link WriteStickyFilter}，非 Servlet 应用零 Web 依赖。</li>
 * </ul>
 */
@AutoConfiguration(afterName = {
	"org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
	"com.mybatisflex.spring.boot.v4.MultiDataSourceAutoConfiguration",
	"com.mybatisflex.spring.boot.v4.MybatisFlexAutoConfiguration",
	"org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
	"org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
	"org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
	"org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration"
})
@ConditionalOnClass(FlexDataSource.class)
@EnableConfigurationProperties(ReadReplicaProperties.class)
public class MugsunDatasourceAutoConfiguration {

	/** Redis 粘滞存储子装配：仅在类路径存在 Spring Data Redis 且容器存在 {@code StringRedisTemplate} 时启用。 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "org.springframework.data.redis.core.StringRedisTemplate")
	static class RedisWriteStickyConfiguration {

		@Bean(name = "mugsunRedisWriteStickyStore")
		@ConditionalOnMissingBean(WriteStickyStore.class)
		@ConditionalOnBean(StringRedisTemplate.class)
		WriteStickyStore mugsunRedisWriteStickyStore(StringRedisTemplate redisTemplate) {
			return new RedisWriteStickyStore(redisTemplate);
		}
	}

	/** Micrometer 指标注册子装配：仅在类路径存在 Micrometer 且容器存在 {@code MeterRegistry} 时启用。 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
	static class MicrometerReplicaMetricsConfiguration {

		@Bean(name = "mugsunMicrometerReplicaMetricsRegistrar")
		@ConditionalOnMissingBean(ReplicaMetricsRegistrar.class)
		@ConditionalOnBean(MeterRegistry.class)
		ReplicaMetricsRegistrar mugsunMicrometerReplicaMetricsRegistrar(MeterRegistry meterRegistry) {
			return (key, healthySupplier, lagSecondsSupplier) -> {
				Gauge.builder(ReadReplicaHealthTracker.METRIC_HEALTHY, healthySupplier,
						s -> s.getAsBoolean() ? 1.0 : 0.0)
					.tag("key", key)
					.description("Read replica health status (1=healthy, 0=unhealthy)")
					.strongReference(true)
					.register(meterRegistry);
				Gauge.builder(ReadReplicaHealthTracker.METRIC_LAG_SECONDS, lagSecondsSupplier,
						DoubleSupplier::getAsDouble)
					.tag("key", key)
					.description("Read replica replication lag in seconds")
					.strongReference(true)
					.register(meterRegistry);
			};
		}
	}

	/** Servlet 写后即读过滤器子装配：仅在 Servlet Web 应用中注册，非 Servlet 应用绝不加载 Web/Servlet 类。 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	@ConditionalOnClass(name = {
		"jakarta.servlet.Filter",
		"org.springframework.web.filter.OncePerRequestFilter"
	})
	static class ServletWriteStickyConfiguration {

		@Bean(name = "mugsunWriteStickyFilter")
		@ConditionalOnMissingBean(WriteStickyFilter.class)
		WriteStickyFilter mugsunWriteStickyFilter(
				ObjectProvider<WriteStickyTracker> trackerProvider,
				ReadReplicaProperties properties,
				ObjectProvider<WriteStickyActorResolver> actorResolverProvider) {
			return new WriteStickyFilter(trackerProvider, properties, actorResolverProvider);
		}
	}

	@Bean(name = "mugsunReadReplicaHealthTracker")
	@ConditionalOnMissingBean
	public ReadReplicaHealthTracker mugsunReadReplicaHealthTracker(
			ObjectProvider<DataSource> dataSourceProvider,
			ReadReplicaProperties properties,
			ObjectProvider<ReplicaMetricsRegistrar> metricsRegistrarProvider) {
		return new ReadReplicaHealthTracker(dataSourceProvider, properties, metricsRegistrarProvider);
	}

	@Bean(name = "mugsunReadOnlyReplicaAspect")
	@ConditionalOnMissingBean
	public ReadOnlyReplicaAspect mugsunReadOnlyReplicaAspect(
			ObjectProvider<DataSource> dataSourceProvider,
			ReadReplicaProperties properties,
			ObjectProvider<TenantDataSourceResolver> tenantResolverProvider,
			ObjectProvider<ReadReplicaHealthTracker> healthTrackerProvider) {
		return new ReadOnlyReplicaAspect(dataSourceProvider, properties, tenantResolverProvider, healthTrackerProvider);
	}

	@Bean(name = "mugsunWriteStickyTracker")
	@ConditionalOnMissingBean
	public WriteStickyTracker mugsunWriteStickyTracker(
			ObjectProvider<WriteStickyStore> remoteStoreProvider,
			ReadReplicaProperties properties) {
		return new WriteStickyTracker(remoteStoreProvider, properties);
	}
}
