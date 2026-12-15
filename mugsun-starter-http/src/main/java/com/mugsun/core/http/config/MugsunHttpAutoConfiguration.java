package com.mugsun.core.http.config;

import com.mugsun.core.http.HttpClientCustomizer;
import com.mugsun.core.http.HttpClientFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.http.client.ClientHttpRequestInterceptor;

/**
 * 声明式 HTTP 客户端自动装配（默认开启，{@code mugsun.http.enabled=false} 关闭）：
 * 注册一个 {@link HttpClientFactory} Bean，应用在自己的配置类里用它把 {@code @HttpClient} 接口做成 Bean。
 *
 * <p>拦截器链从容器收集全部 {@code ClientHttpRequestInterceptor} Bean（按 {@code @Order} 排序），
 * 定制钩子收集全部 {@link HttpClientCustomizer} Bean。mugsun-starter-trace 的出站传播拦截器
 * （{@code TracePropagationClientInterceptor}）就是在这个链里被带上的——两个 starter 同时引入时，
 * 本模块的每个客户端自动带链路头；只引本模块时链里只有应用自己的拦截器。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.http", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(HttpClientProperties.class)
public class MugsunHttpAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public HttpClientFactory httpClientFactory(HttpClientProperties properties, Environment environment,
											   ObjectProvider<ClientHttpRequestInterceptor> interceptors,
											   ObjectProvider<HttpClientCustomizer> customizers) {
		return new HttpClientFactory(properties, environment,
			interceptors.orderedStream().toList(),
			customizers.orderedStream().toList());
	}
}
