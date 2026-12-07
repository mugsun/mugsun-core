package com.mugsun.core.tx.coordinator;

/**
 * 分布式事务协调器扩展点：默认提供本地事务桥接与 Seata 反射适配器，也可注册自定义实现覆盖。
 */
public interface TxCoordinator {

	/** 按给定规格执行业务回调，管理全局事务开启、提交与回滚 */
	<T> T execute(TxSpec spec, TxAction<T> action) throws Throwable;

	/** 返回当前生效的全局事务编号，不在事务中返回 null */
	String currentXid();
}
