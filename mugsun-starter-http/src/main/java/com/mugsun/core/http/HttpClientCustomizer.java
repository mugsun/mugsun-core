package com.mugsun.core.http;

import org.springframework.web.client.RestClient;

/**
 * 每个声明式客户端构建时的定制钩子（在拦截器链之后执行，改 {@link RestClient.Builder}）：
 * 换消息转换器、加默认头、换请求工厂等都在这里做。容器里可以注册多个，按 {@code @Order} 顺序执行；
 * 链路追踪的传播拦截器是作为 {@code ClientHttpRequestInterceptor} Bean 收集的，不走这里。
 */
@FunctionalInterface
public interface HttpClientCustomizer {

	/**
	 * 定制指定声明式 HTTP 客户端的 {@link RestClient.Builder}。
	 *
	 * @param builder    待构建的 RestClient 构建器（已带基地址、超时与拦截器链）
	 * @param clientName 客户端名（注解 name 或接口简单名）
	 * @param baseUrl    本次解析出的基地址（已做占位符解析）
	 */
	void customize(RestClient.Builder builder, String clientName, String baseUrl);
}
