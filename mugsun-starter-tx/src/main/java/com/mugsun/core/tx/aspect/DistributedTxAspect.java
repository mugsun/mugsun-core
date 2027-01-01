package com.mugsun.core.tx.aspect;

import com.mugsun.core.tx.annotation.DistributedTx;
import com.mugsun.core.tx.coordinator.TxSpec;
import com.mugsun.core.tx.template.TxTemplate;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;

import java.util.List;

/**
 * {@link DistributedTx} 切面：排序在分布式锁之内、本地事务之外，确保锁释放前全局事务已经提交或回滚。
 */
@Aspect
public class DistributedTxAspect implements Ordered {

	/** 位于 DistributedLockAspect（HIGHEST_PRECEDENCE + 50）之内、默认的 {@code @Transactional} 之外。 */
	public static final int ORDER = Ordered.LOWEST_PRECEDENCE - 500;

	private final TxTemplate txTemplate;
	private final int defaultTimeoutSeconds;

	public DistributedTxAspect(TxTemplate txTemplate, int defaultTimeoutSeconds) {
		this.txTemplate = txTemplate;
		this.defaultTimeoutSeconds = defaultTimeoutSeconds <= 0 ? 60 : defaultTimeoutSeconds;
	}

	@Around("@annotation(distributedTx)")
	public Object around(ProceedingJoinPoint joinPoint, DistributedTx distributedTx) throws Throwable {
		String name = distributedTx.name();
		if (name == null || name.isBlank()) {
			MethodSignature sig = (MethodSignature) joinPoint.getSignature();
			name = sig.getDeclaringType().getSimpleName() + "#" + sig.getName();
		}
		int timeout = distributedTx.timeoutSeconds() > 0 ? distributedTx.timeoutSeconds() : defaultTimeoutSeconds;
		TxSpec spec = new TxSpec(name, timeout, List.of(distributedTx.rollbackFor()));
		return txTemplate.execute(spec, joinPoint::proceed);
	}

	@Override
	public int getOrder() {
		return ORDER;
	}
}
