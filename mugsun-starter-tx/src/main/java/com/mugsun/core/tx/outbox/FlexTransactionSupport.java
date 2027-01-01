package com.mugsun.core.tx.outbox;

import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import com.mybatisflex.core.transaction.TransactionContext;
import com.mybatisflex.core.transaction.TransactionalManager;
import com.mybatisflex.spring.FlexTransactionManager;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.IdentityHashMap;

/** 仅在 Flex 核心类可见时加载，Spring 适配器可独立缺席。 */
final class FlexTransactionSupport {

	private static final String SPRING_MANAGER = "com.mybatisflex.spring.FlexTransactionManager";

	private FlexTransactionSupport() {
	}

	static boolean enlisted(DataSource source) {
		return hasXid() && isFlexDataSource(source);
	}

	private static boolean hasXid() {
		String xid = TransactionContext.getXID();
		return xid != null && !xid.isBlank();
	}

	// JdbcTemplate 先执行时，Spring 会绑定同步连接，但并不负责提交 Flex 事务。
	// 只查询 Flex 已登记的连接，不为校验主动从数据源获取连接。
	static boolean isEnlistedHolder(DataSource source, ConnectionHolder holder) {
		String xid = TransactionContext.getXID();
		if (holder == null || xid == null || xid.isBlank() || !OutboxTransaction.hasConnection(holder)) {
			return false;
		}
		try {
			FlexDataSource flex = unwrapFlexDataSource(source);
			if (flex == null) {
				return false;
			}
			String key = DataSourceKey.get();
			if (key == null || key.isBlank()) {
				key = flex.getDefaultDataSourceKey();
			}
			Connection expected = TransactionalManager.getConnection(xid, key);
			return expected != null && samePhysicalConnection(holder.getConnection(), expected);
		} catch (SQLException | RuntimeException ex) {
			return false;
		}
	}

	private static boolean samePhysicalConnection(Connection actual, Connection expected) throws SQLException {
		if (actual == expected || DataSourceUtils.getTargetConnection(actual) == expected) {
			return true;
		}
		Connection physical = physicalConnection(actual);
		return physical != null && physical == physicalConnection(expected);
	}

	private static Connection physicalConnection(Connection connection) throws SQLException {
		var visited = new IdentityHashMap<Connection, Boolean>();
		while (connection != null) {
			Connection target = DataSourceUtils.getTargetConnection(connection);
			if (visited.put(target, Boolean.TRUE) != null) {
				return null;
			}
			if (!target.isWrapperFor(Connection.class)) {
				return target;
			}
			connection = target.unwrap(Connection.class);
			if (connection == target) {
				return target;
			}
		}
		return null;
	}

	private static FlexDataSource unwrapFlexDataSource(DataSource source) throws SQLException {
		DataSource target = unwrapDelegates(source, false);
		if (target instanceof FlexDataSource flex) {
			return flex;
		}
		return target != null && target.isWrapperFor(FlexDataSource.class) ? target.unwrap(FlexDataSource.class) : null;
	}

	static boolean isFlexDataSource(DataSource source) {
		try {
			DataSource target = unwrapDelegates(source, true);
			return target instanceof FlexDataSource || (target != null && target.isWrapperFor(FlexDataSource.class));
		} catch (SQLException | RuntimeException ex) {
			return false;
		}
	}

	private static DataSource unwrapDelegates(DataSource current, boolean checkHolders) {
		if (!(current instanceof DelegatingDataSource)) {
			return current;
		}
		var visited = new IdentityHashMap<DataSource, Boolean>();
		while (current instanceof DelegatingDataSource delegate) {
			if (visited.put(current, Boolean.TRUE) != null) {
				return null;
			}
			current = delegate.getTargetDataSource();
			if (checkHolders && current != null
				&& TransactionSynchronizationManager.getResource(current) instanceof ConnectionHolder holder
				&& !OutboxTransaction.isHolderActive(holder) && !isEnlistedHolder(current, holder)) {
				return null;
			}
		}
		return current;
	}

	static boolean manages(PlatformTransactionManager manager, DataSource source) {
		return OutboxTransaction.isPresent(SPRING_MANAGER) && SpringBridge.supports(manager) && isFlexDataSource(source);
	}

	static PlatformTransactionManager newTransactionManagerIfFlex(DataSource source) {
		return OutboxTransaction.isPresent(SPRING_MANAGER) && isFlexDataSource(source) ? SpringBridge.create() : null;
	}

	// Flex 按方法名拦截 rollback，带保存点的重载也会被吞掉。先穿过 JdbcTemplate 的关闭保护代理。
	static Connection unwrapForSavepoint(Connection connection) throws SQLException {
		if (!hasXid() || !Proxy.isProxyClass(connection.getClass())) {
			return connection;
		}
		Connection current = DataSourceUtils.getTargetConnection(connection);
		var visited = new IdentityHashMap<Connection, Boolean>();
		while (Proxy.isProxyClass(current.getClass())) {
			boolean flex = Proxy.getInvocationHandler(current).getClass().getName()
				.equals(FlexDataSource.class.getName() + "$ConnectionHandler");
			try {
				if (visited.put(current, Boolean.TRUE) == null && current.isWrapperFor(Connection.class)) {
					Connection next = current.unwrap(Connection.class);
					if (next != null && !visited.containsKey(next)) {
						current = next;
						continue;
					}
				}
			} catch (SQLException | RuntimeException ex) {
				if (flex) {
					throw new SQLException("无法解包 Flex 事务连接以回滚保存点", ex);
				}
			}
			if (flex) {
				throw new SQLException("无法解包 Flex 事务连接以回滚保存点");
			}
			break;
		}
		return current;
	}

	private static final class SpringBridge {
		static boolean supports(PlatformTransactionManager manager) {
			return manager instanceof FlexTransactionManager;
		}

		static PlatformTransactionManager create() {
			return new FlexTransactionManager();
		}
	}
}
