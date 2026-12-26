package com.mugsun.core.cloud.annotation;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.core.annotation.AliasFor;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Mugsun 微服务组合启动注解：一键启用 Spring Boot 自动装配、Nacos 服务注册发现与 OpenFeign 客户端扫描。
 * <p>默认扫描 {@code com.mugsun} 下的 {@code @FeignClient} 接口，可通过 {@link #feignBasePackages()} 按需覆盖。
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@EnableDiscoveryClient
@EnableFeignClients(basePackages = "com.mugsun")
@SpringBootApplication
public @interface MugsunCloudApplication {

	/**
	 * OpenFeign 客户端扫描基包（默认 {@code com.mugsun}）。
	 *
	 * @return OpenFeign 客户端扫描基包数组
	 */
	@AliasFor(annotation = EnableFeignClients.class, attribute = "basePackages")
	String[] feignBasePackages() default {"com.mugsun"};

	/**
	 * Spring Boot 组件扫描基包（默认使用启动类所在包）。
	 *
	 * @return Spring Boot 组件扫描基包数组
	 */
	@AliasFor(annotation = SpringBootApplication.class, attribute = "scanBasePackages")
	String[] scanBasePackages() default {};
}
