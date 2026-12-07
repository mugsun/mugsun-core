package com.mugsun.core.tx.coordinator;

import java.util.List;

/**
 * 一次分布式事务调用的规格描述。
 */
public record TxSpec(
	String name,
	int timeoutSeconds,
	List<Class<? extends Throwable>> rollbackFor
) {

	public TxSpec {
		name = (name == null || name.isBlank()) ? "unnamed-tx" : name;
		timeoutSeconds = timeoutSeconds <= 0 ? 60 : timeoutSeconds;
		rollbackFor = (rollbackFor == null || rollbackFor.isEmpty())
			? List.of(Exception.class)
			: List.copyOf(rollbackFor);
	}

	/** 判断给定异常是否应触发回滚 */
	public boolean shouldRollback(Throwable throwable) {
		if (throwable instanceof Error) {
			return true;
		}
		for (Class<? extends Throwable> type : rollbackFor) {
			if (type.isInstance(throwable)) {
				return true;
			}
		}
		return false;
	}
}
