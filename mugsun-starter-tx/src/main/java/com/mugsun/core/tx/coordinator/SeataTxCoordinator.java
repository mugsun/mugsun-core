package com.mugsun.core.tx.coordinator;

import com.mugsun.core.tx.context.TxContext;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Seata 全局事务适配器：通过反射对接 Apache Seata（{@code org.apache.seata.*}）或旧坐标（{@code io.seata.*}），
 * 避免在 {@code mugsun-core} 强绑特定版本 Seata 依赖，应用按需引入 Seata starter 即可自动接管。
 */
public class SeataTxCoordinator implements TxCoordinator {

	private static final String[] CONTEXT_CLASSES = {
		"org.apache.seata.tm.api.GlobalTransactionContext",
		"io.seata.tm.api.GlobalTransactionContext"
	};

	private final Method getCurrentOrCreate;
	private final Method getCurrent;

	SeataTxCoordinator(Class<?> contextClass) throws NoSuchMethodException {
		this.getCurrentOrCreate = contextClass.getMethod("getCurrentOrCreate");
		this.getCurrent = contextClass.getMethod("getCurrent");
	}

	/** 检测类路径是否存在 Seata 客户端；不存在返回 null */
	public static SeataTxCoordinator tryCreate(ClassLoader classLoader) {
		for (String name : CONTEXT_CLASSES) {
			try {
				Class<?> cls = Class.forName(name, false, classLoader);
				return new SeataTxCoordinator(cls);
			} catch (ClassNotFoundException | NoSuchMethodException ignored) {
			}
		}
		return null;
	}

	@Override
	public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
		Object tx = invokeStatic(getCurrentOrCreate);
		Class<?> txClass = tx.getClass();
		Method begin = txClass.getMethod("begin", int.class, String.class);
		Method commit = txClass.getMethod("commit");
		Method rollback = txClass.getMethod("rollback");
		Method getXid = txClass.getMethod("getXid");

		invoke(begin, tx, spec.timeoutSeconds() * 1000, spec.name());
		String xid = (String) invoke(getXid, tx);
		String previous = TxContext.bind(xid);
		try {
			T result;
			try {
				result = action.execute();
			} catch (Throwable businessFailure) {
				finish(spec.shouldRollback(businessFailure) ? rollback : commit, tx, xid, businessFailure);
				throw businessFailure;
			}
			// 提交异常时结果未知，不再按业务异常决定第二次终结。
			finish(commit, tx, xid, null);
			return result;
		} finally {
			TxContext.restore(previous);
		}
	}

	private static void finish(Method operation, Object tx, String xid, Throwable businessFailure) throws Throwable {
		try {
			invoke(operation, tx);
		} catch (Throwable failure) {
			failure.addSuppressed(new IllegalStateException("Seata " + operation.getName() + " 失败，XID=" + xid));
			if (businessFailure == null) {
				throw failure;
			}
			if (failure != businessFailure) {
				businessFailure.addSuppressed(failure);
			}
		}
	}

	@Override
	public String currentXid() {
		try {
			Object tx = invokeStatic(getCurrent);
			if (tx == null) {
				return TxContext.currentXid();
			}
			Object xid = tx.getClass().getMethod("getXid").invoke(tx);
			return xid instanceof String s && !s.isBlank() ? s : TxContext.currentXid();
		} catch (Throwable ignored) {
			return TxContext.currentXid();
		}
	}

	private static Object invokeStatic(Method method) throws Throwable {
		return invoke(method, null);
	}

	private static Object invoke(Method method, Object target, Object... args) throws Throwable {
		try {
			return method.invoke(target, args);
		} catch (InvocationTargetException e) {
			throw e.getTargetException();
		}
	}
}
