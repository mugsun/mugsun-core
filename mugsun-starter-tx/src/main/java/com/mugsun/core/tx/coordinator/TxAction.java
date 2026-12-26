package com.mugsun.core.tx.coordinator;

/**
 * 在分布式事务边界内执行的业务回调。
 */
@FunctionalInterface
public interface TxAction<T> {

	T execute() throws Throwable;
}
