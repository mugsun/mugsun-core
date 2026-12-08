package com.mugsun.core.tx.coordinator;

import com.mugsun.core.tx.context.TxContext;

import java.lang.reflect.Method;

/**
 * Seata XID 跨服务透传桥接器：供 RPC 过滤器在被调服务入口绑定 / 解绑上游透传的全局事务 XID。
 * 类路径存在 Apache Seata（或旧 {@code io.seata}）的 {@code RootContext} 时同时同步到 Seata 线程上下文。
 */
public final class SeataXidBridge {

	private static final String[] ROOT_CONTEXT_CLASSES = {
		"org.apache.seata.core.context.RootContext",
		"io.seata.core.context.RootContext"
	};

	private static volatile boolean resolved;
	private static Method bindMethod;
	private static Method unbindMethod;
	private static Method getXidMethod;

	private SeataXidBridge() {
	}

	/** 绑定上游透传的 XID，返回之前已绑定的 XID 供退出时恢复 */
	public static String bindXid(String xid) {
		String previous = TxContext.bind(xid);
		if (xid != null && !xid.isBlank()) {
			ensureResolved();
			if (bindMethod != null) {
				try {
					bindMethod.invoke(null, xid);
				} catch (Throwable ignored) {
					// 反射调用异常时不阻断主流程
				}
			}
		}
		return previous;
	}

	/** 退出时恢复先前的 XID（若先前为空则解绑） */
	public static void restoreXid(String previousXid) {
		TxContext.restore(previousXid);
		ensureResolved();
		try {
			if (previousXid == null || previousXid.isBlank()) {
				if (unbindMethod != null) {
					unbindMethod.invoke(null);
				}
			} else if (bindMethod != null) {
				bindMethod.invoke(null, previousXid);
			}
		} catch (Throwable ignored) {
			// 反射清理失败不覆盖业务异常
		}
	}

	/** 读取当前有效 XID（优先 Seata RootContext，其次 TxContext） */
	public static String currentXid() {
		ensureResolved();
		if (getXidMethod != null) {
			try {
				Object xid = getXidMethod.invoke(null);
				if (xid instanceof String s && !s.isBlank()) {
					return s;
				}
			} catch (Throwable ignored) {
				// 退回 TxContext
			}
		}
		return TxContext.currentXid();
	}

	private static void ensureResolved() {
		if (resolved) {
			return;
		}
		synchronized (SeataXidBridge.class) {
			if (resolved) {
				return;
			}
			ClassLoader cl = Thread.currentThread().getContextClassLoader();
			if (cl == null) {
				cl = SeataXidBridge.class.getClassLoader();
			}
			for (String name : ROOT_CONTEXT_CLASSES) {
				try {
					Class<?> cls = Class.forName(name, false, cl);
					bindMethod = cls.getMethod("bind", String.class);
					unbindMethod = cls.getMethod("unbind");
					getXidMethod = cls.getMethod("getXID");
					break;
				} catch (ClassNotFoundException | NoSuchMethodException ignored) {
					// 尝试下一组包名
				}
			}
			resolved = true;
		}
	}
}
