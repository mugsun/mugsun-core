package com.mugsun.core.cloud.config;

import com.alibaba.cloud.sentinel.feign.SentinelContractHolder;
import com.alibaba.cloud.sentinel.feign.SentinelFeignAutoConfiguration;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.adapter.spring.webmvc_v6x.callback.BlockExceptionHandler;
import com.mugsun.core.cloud.sentinel.MugsunBlockExceptionHandler;
import com.mugsun.core.cloud.sentinel.MugsunFeignSentinel;
import feign.Feign;
import feign.RequestInterceptor;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Scope;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mugsun Cloud 自动装配：
 * <ul>
 * <li>Servlet Web 应用下注册多语言 429 + {@code Retry-After} 的 {@link MugsunBlockExceptionHandler}；</li>
 * <li>开启 {@code feign.sentinel.enabled=true} 时在 {@link SentinelFeignAutoConfiguration} 之前提供
 * {@link MugsunFeignSentinel} 原型构建器，统一挂载 Sentinel 埋点与默认 {@code MugsunFallbackFactory}。</li>
 * </ul>
 */
@AutoConfiguration(before = SentinelFeignAutoConfiguration.class)
@EnableConfigurationProperties(MugsunCloudProperties.class)
@ConditionalOnProperty(prefix = MugsunCloudProperties.PREFIX, name = "enabled", havingValue = "true", matchIfMissing = true)
public class MugsunCloudAutoConfiguration {

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	@ConditionalOnClass({BlockExceptionHandler.class, HttpServletResponse.class})
	@ConditionalOnProperty(prefix = MugsunCloudProperties.PREFIX + ".sentinel", name = "block-handler-enabled",
		havingValue = "true", matchIfMissing = true)
	static class ServletSentinelConfiguration {

		@Bean
		@ConditionalOnMissingBean(BlockExceptionHandler.class)
		BlockExceptionHandler mugsunBlockExceptionHandler(ObjectProvider<JsonMapper> jsonMapperProvider,
				MugsunCloudProperties properties) {
			JsonMapper mapper = jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
			return new MugsunBlockExceptionHandler(mapper, properties.getSentinel().getRetryAfterSeconds());
		}
	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass({SphU.class, Feign.class, SentinelContractHolder.class})
	@ConditionalOnProperty(name = "feign.sentinel.enabled", havingValue = "true")
	static class FeignSentinelConfiguration {

		@Bean
		@Primary
		@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
		Feign.Builder mugsunFeignSentinelBuilder(ObjectProvider<JsonMapper> jsonMapperProvider,
				ObjectProvider<RequestInterceptor> requestInterceptors) {
			JsonMapper mapper = jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
			MugsunFeignSentinel.Builder builder = MugsunFeignSentinel.builder(mapper);
			requestInterceptors.orderedStream().forEach(builder::requestInterceptor);
			return builder;
		}
	}
}
