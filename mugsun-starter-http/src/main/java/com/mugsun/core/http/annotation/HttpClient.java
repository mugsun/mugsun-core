package com.mugsun.core.http.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明一个 REST 声明式客户端接口：方法上用 Spring 的 {@code @GetExchange} 等注解声明路径，
 * 由 {@code com.mugsun.core.http.HttpClientFactory} 生成代理（底层是 Spring Framework 的
 * {@code HttpServiceProxyFactory} + RestClient），无需引入 OpenFeign，也无需手写请求样板。
 *
 * <pre>
 * &#64;HttpClient(name = "user", baseUrl = "http://user-service")
 * interface UserApi {
 *     &#64;GetExchange("/users/{id}")
 *     User get(@PathVariable long id);
 * }
 * // 在配置类里：&#64;Bean UserApi userApi(HttpClientFactory factory) { return factory.create(UserApi.class); }
 * </pre>
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface HttpClient {

	/** 客户端名：只用于日志、bulkhead 标识与定制钩子区分是哪一个客户端；留空时用接口简单名 */
	String name() default "";

	/**
	 * 目标服务基地址（可含 {@code ${...}} 占位符，按环境解析）。
	 * 留空时依次看 {@link #baseUrlProperty()} 与配置 {@code mugsun.http.base-url}。
	 */
	String baseUrl() default "";

	/** 可选配置项名（例如 {@code mugsun.http.user.base-url}），配了则优先按配置值解析基地址（与 rpc 版 InnerExchange 的 serviceProperty 同形） */
	String baseUrlProperty() default "";
}
