package com.mugsun.core.cloud.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 内部服务调用标记注解：标注在 Controller 类或方法上，声明该接口仅供微服务内部 Feign 调用，
 * 禁止外部经网关访问，并可配合零信任调用方白名单（{@link #allowedCallers()}）做双向 HMAC/mTLS 校验。
 * <p>类上标注 {@code @Inner} 后，个别需对外开放的方法可标注 {@code @Inner(false)} 豁免。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@Documented
public @interface Inner {

	/**
	 * 是否要求内部调用校验；{@code false} 表示在类级注解下对该方法豁免。
	 *
	 * @return {@code true} 表示仅限内部调用，{@code false} 表示豁免
	 */
	boolean value() default true;

	/**
	 * 允许调用的来源服务名白名单（为空时交由服务级默认拒绝/配置策略决定）。
	 *
	 * @return 允许调用的来源服务名数组
	 */
	String[] allowedCallers() default {};
}
