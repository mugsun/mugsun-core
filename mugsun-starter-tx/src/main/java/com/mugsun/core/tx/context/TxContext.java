package com.mugsun.core.tx.context;

/**
 * 当前线程的分布式事务上下文：对外暴露全局事务编号（XID），便于日志关联与跨服务透传。
 */
public final class TxContext {

	private static final ThreadLocal<String> XID = new ThreadLocal<>();

	private TxContext() {
	}

	/** 返回当前线程绑定的 XID，未在分布式事务中时返回 null */
	public static String currentXid() {
		return XID.get();
	}

	/** 当前线程是否处于分布式事务中 */
	public static boolean isInGlobalTx() {
		String id = XID.get();
		return id != null && !id.isBlank();
	}

	/** 绑定 XID 并返回旧值（用于可重入嵌套恢复） */
	public static String bind(String xid) {
		String previous = XID.get();
		if (xid == null || xid.isBlank()) {
			XID.remove();
		} else {
			XID.set(xid);
		}
		return previous;
	}

	/** 恢复到外层 XID */
	public static void restore(String previous) {
		if (previous == null || previous.isBlank()) {
			XID.remove();
		} else {
			XID.set(previous);
		}
	}
}
