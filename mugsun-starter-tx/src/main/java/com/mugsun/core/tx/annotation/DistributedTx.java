package com.mugsun.core.tx.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明分布式事务边界：通过 {@link com.mugsun.core.tx.coordinator.TxCoordinator} 统一调度，
 * 可在不改业务代码的前提下在本地事务与 Seata 全局事务之间切换。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface DistributedTx {

	/** 事务名称，留空时取「类名#方法名」 */
	String name() default "";

	/**
	 * 超时时间（秒），{@code <= 0} 时采用 {@code mugsun.tx.default-timeout-seconds}。
	 *
	 * @return 超时时间（秒）
	 */
	int timeoutSeconds() default 0;

	/** 触发回滚的异常类型 */
	Class<? extends Throwable>[] rollbackFor() default { Exception.class };
}
