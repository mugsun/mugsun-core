package com.mugsun.core.tx.hook;

/** 事务完成回调观察到的结果。 */
public enum CompletionStatus {

	/** 事务已提交。 */
	COMMITTED,

	/** 事务已回滚。 */
	ROLLED_BACK,

	/** 事务已结束，但无法确定提交或回滚结果。 */
	UNKNOWN,

	/** 当前没有可注册同步的事务，回调立即执行。 */
	NO_TRANSACTION
}
