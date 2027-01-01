package com.mugsun.core.tx.outbox;

import com.mugsun.core.tx.hook.TransactionHooks;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.ClassUtils;

import javax.sql.DataSource;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

/** 同一物理事务共享阶段标记，挂起事务时 Spring 同时挂起它的同步回调。 */
final class OutboxTransaction implements TransactionSynchronization {

	private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
	private boolean completing;

	static <T> T write(DataSource source, String message, Supplier<T> operation) {
		requireActive(source, message);
		return withConnection(source, operation);
	}

	// 仅为本次写入临时绑定连接，避免占用后续业务访问的数据源键。已有绑定始终由 Spring 管理。
	private static <T> T withConnection(DataSource source, Supplier<T> operation) {
		if (source == null || TransactionSynchronizationManager.hasResource(source)) {
			return operation.get();
		}
		// 事务感知代理也会通过 DataSourceUtils 取目标连接。Flex 的委托链已在准入时检查过环。
		for (DataSource current = source; current instanceof DelegatingDataSource delegate; ) {
			current = delegate.getTargetDataSource();
			if (delegate instanceof TransactionAwareDataSourceProxy) {
				return withConnection(current, () -> bind(source, operation));
			}
		}
		return bind(source, operation);
	}

	private static <T> T bind(DataSource source, Supplier<T> operation) {
		try (Connection connection = source.getConnection()) {
			TransactionSynchronizationManager.bindResource(source, new ConnectionHolder(connection));
			try {
				return operation.get();
			} finally {
				TransactionSynchronizationManager.unbindResource(source);
			}
		} catch (SQLException ex) {
			throw new CannotGetJdbcConnectionException("无法使用 Outbox 事务连接", ex);
		}
	}

	static void requireActive(DataSource source, String message) {
		if (!TransactionHooks.isTransactionActive() || (source != null && !enlisted(source))) {
			throw new IllegalStateException(message);
		}
		var callbacks = TransactionSynchronizationManager.getSynchronizations();
		boolean registered = false;
		for (var callback : callbacks) {
			if (callback instanceof OutboxTransaction phase) {
				if (phase.completing) {
					throw new IllegalStateException(message);
				}
				if (callbacks.getFirst() == phase) {
					return;
				}
				registered = true;
				break;
			}
		}
		// 首次访问或同优先级回调排在标记之前时，Spring 可能正运行完成回调但尚未解绑连接。
		// 只检查本事务仍注册的回调，外层回调挂起后不阻止 REQUIRES_NEW。
		if (!callbacks.isEmpty() && WALKER.walk(frames -> frames.anyMatch(frame ->
			("beforeCompletion".equals(frame.getMethodName()) || "afterCommit".equals(frame.getMethodName())
				|| "afterCompletion".equals(frame.getMethodName()))
				&& TransactionSynchronization.class.isAssignableFrom(frame.getDeclaringClass())
				&& callbacks.stream().anyMatch(frame.getDeclaringClass()::isInstance)))) {
			throw new IllegalStateException(message);
		}
		if (!registered) {
			TransactionSynchronizationManager.registerSynchronization(new OutboxTransaction());
		}
	}

	@Override
	public int getOrder() {
		return HIGHEST_PRECEDENCE;
	}

	@Override
	public void beforeCompletion() {
		completing = true;
	}

	static boolean enlisted(DataSource source) {
		// 仅参与同步的连接必须确实属于当前 Flex 事务和数据源键。
		if (TransactionSynchronizationManager.getResource(source) instanceof ConnectionHolder holder) {
			return enlisted(source, holder);
		}
		if (source instanceof TransactionAwareDataSourceProxy proxy) {
			DataSource target = proxy.getTargetDataSource();
			if (target != null && TransactionSynchronizationManager.getResource(target) instanceof ConnectionHolder holder) {
				return enlisted(target, holder);
			}
		}
		return isFlexPresent() && FlexTransactionSupport.enlisted(source);
	}

	private static boolean enlisted(DataSource source, ConnectionHolder holder) {
		return isHolderActive(holder) || (isFlexPresent() && FlexTransactionSupport.isEnlistedHolder(source, holder));
	}

	static boolean manages(PlatformTransactionManager manager, DataSource source) {
		return isFlexPresent() && FlexTransactionSupport.manages(manager, source);
	}

	static PlatformTransactionManager defaultTransactionManager(DataSource source) {
		if (isFlexPresent()) {
			var manager = FlexTransactionSupport.newTransactionManagerIfFlex(source);
			if (manager != null) {
				return manager;
			}
		}
		return new DataSourceTransactionManager(source);
	}

	static Connection unwrapSavepointConnection(Connection connection) throws SQLException {
		return isFlexPresent() ? FlexTransactionSupport.unwrapForSavepoint(connection) : connection;
	}

	private static boolean isFlexPresent() {
		return isPresent("com.mybatisflex.core.transaction.TransactionContext")
			&& isPresent("com.mybatisflex.core.datasource.FlexDataSource");
	}

	static boolean isPresent(String name) {
		ClassLoader context = ClassUtils.getDefaultClassLoader();
		ClassLoader owner = OutboxTransaction.class.getClassLoader();
		return ClassUtils.isPresent(name, context) && (context == owner || ClassUtils.isPresent(name, owner));
	}

	static boolean isHolderActive(ConnectionHolder holder) {
		return probe(JdbcProbe.ACTIVE, holder);
	}

	static boolean hasConnection(ConnectionHolder holder) {
		return probe(JdbcProbe.HAS_CONNECTION, holder);
	}

	private static boolean probe(MethodHandle method, ConnectionHolder holder) {
		try {
			return (boolean) method.invokeExact(holder);
		} catch (RuntimeException | Error ex) {
			throw ex;
		} catch (Throwable ex) {
			throw new IllegalStateException("无法确认 JDBC 事务状态", ex);
		}
	}

	// Spring 将这两个方法声明为 protected。只缓存未绑定的方法句柄，不持有连接或数据源。
	private static final class JdbcProbe {
		static final MethodHandle ACTIVE;
		static final MethodHandle HAS_CONNECTION;

		static {
			try {
				var lookup = MethodHandles.privateLookupIn(ConnectionHolder.class, MethodHandles.lookup());
				var predicate = MethodType.methodType(boolean.class);
				ACTIVE = lookup.findVirtual(ConnectionHolder.class, "isTransactionActive", predicate);
				HAS_CONNECTION = lookup.findVirtual(ConnectionHolder.class, "hasConnection", predicate);
			} catch (ReflectiveOperationException ex) {
				throw new ExceptionInInitializerError(ex);
			}
		}
	}
}
