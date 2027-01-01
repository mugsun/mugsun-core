package com.mugsun.core.tx.outbox;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 基于主键唯一约束的 JDBC 幂等去重表实现：应在消费者业务事务内调用 {@link #tryMarkProcessed}，
 * 业务失败回滚时去重记录一并回滚，确保重试时仍能正确执行。
 */
public class JdbcProcessedEventStore implements ProcessedEventStore {

	private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

	private final JdbcTemplate jdbc;
	private final String table;
	private volatile InsertPlan plan;

	private record InsertPlan(JdbcDialect dialect, String sql, boolean useSavepoint) {}

	public JdbcProcessedEventStore(JdbcTemplate jdbc) {
		this(jdbc, "sys_tx_processed_event");
	}

	public JdbcProcessedEventStore(JdbcTemplate jdbc, String tableName) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		if (tableName == null || !SAFE_TABLE.matcher(tableName).matches()) {
			throw new IllegalArgumentException("不合规的幂等去重表名：" + tableName);
		}
		this.table = tableName;
	}

	DataSource dataSource() {
		return Objects.requireNonNull(jdbc.getDataSource());
	}

	public String createTableDdl() {
		return "CREATE TABLE IF NOT EXISTS " + table + " ("
			+ "consumer_group VARCHAR(64) NOT NULL, "
			+ "event_id VARCHAR(64) NOT NULL, "
			+ "processed_at TIMESTAMP(6) NOT NULL, "
			+ "PRIMARY KEY (consumer_group, event_id)"
			+ ")";
	}

	@Override
	public boolean tryMarkProcessed(String consumerGroup, String eventId, Instant processedAt) {
		IdempotentConsumerGuard.validateIdentifiers(consumerGroup, eventId);
		Objects.requireNonNull(processedAt, "processedAt must not be null");
		return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
			InsertPlan current = plan;
			if (current == null) {
				current = insertPlan(connection);
				plan = current;
			}
			Savepoint point = current.useSavepoint() && !connection.getAutoCommit() ? connection.setSavepoint() : null;
			Throwable failure = null;
			boolean rolledBack = false;
			boolean inserted = false;
			try (var statement = connection.prepareStatement(current.sql())) {
				statement.setString(1, consumerGroup);
				statement.setString(2, eventId);
				statement.setTimestamp(3, Timestamp.from(processedAt.truncatedTo(ChronoUnit.MICROS)));
				inserted = statement.executeUpdate() == 1;
				return inserted;
			} catch (SQLException | RuntimeException ex) {
				failure = ex;
				if (point != null) {
					try {
						OutboxTransaction.unwrapSavepointConnection(connection).rollback(point);
						rolledBack = true;
					} catch (SQLException rollbackFailure) {
						// 回滚失败后事务状态不确定，不能把重复键当作已安全处理。
						ex.addSuppressed(rollbackFailure);
						throw ex;
					}
				}
				if (ex instanceof DuplicateKeyException || (ex instanceof SQLException sql
					&& (current.dialect().duplicateKey(sql) || jdbc.getExceptionTranslator()
						.translate("insert processed event", current.sql(), sql) instanceof DuplicateKeyException))) {
					return false;
				}
				throw ex;
			} finally {
				// Oracle 和达梦由事务结束释放保存点，驱动可能以普通 SQLException 报告不支持。
				if (point != null && current.dialect() != JdbcDialect.ORACLE && (failure == null || rolledBack)) {
					release(connection, point, failure, inserted);
				}
			}
		}));
	}

	private static void release(Connection connection, Savepoint point, Throwable failure, boolean inserted)
		throws SQLException {
		try {
			connection.releaseSavepoint(point);
		} catch (SQLException cleanup) {
			if (failure != null) {
				failure.addSuppressed(cleanup);
			} else if (inserted && !(cleanup instanceof SQLFeatureNotSupportedException)) {
				throw cleanup;
			}
		}
	}

	private InsertPlan insertPlan(Connection connection) throws SQLException {
		String columns = " (consumer_group, event_id, processed_at)";
		String values = columns + " VALUES (?, ?, ?)";
		String insert = "INSERT INTO " + table + values;
		String match = " ON (t.consumer_group = s.consumer_group AND t.event_id = s.event_id)"
			+ " WHEN NOT MATCHED THEN INSERT" + columns + " VALUES (s.consumer_group, s.event_id, s.processed_at)";
		JdbcDialect dialect = JdbcDialect.detect(connection.getMetaData());
		return switch (dialect) {
			case POSTGRES -> new InsertPlan(dialect, insert + " ON CONFLICT (consumer_group, event_id) DO NOTHING", false);
			// CLIENT_FOUND_ROWS 下无变化的重复键更新也能返回 1。普通 INSERT 通过唯一键异常判重。
			case MYSQL, MYSQL_8 -> new InsertPlan(dialect, insert, false);
			case ORACLE -> new InsertPlan(dialect, "MERGE INTO " + table
				+ " t USING (SELECT ? consumer_group, ? event_id, ? processed_at FROM DUAL) s" + match, true);
			case SQL_SERVER -> new InsertPlan(dialect, "MERGE INTO " + table
				+ " WITH (HOLDLOCK) AS t USING (VALUES (?, ?, ?)) AS s" + columns + match + ";", false);
			case H2 -> {
				// H2 的 PostgreSQL 模式仅支持省略冲突目标的形式，去重表只有一个联合主键。
				try (var statement = connection.createStatement();
					 var rows = statement.executeQuery(
						 "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'MODE'")) {
					yield rows.next() && "PostgreSQL".equalsIgnoreCase(rows.getString(1))
						? new InsertPlan(dialect, insert + " ON CONFLICT DO NOTHING", false)
						: new InsertPlan(dialect, insert, true);
				}
			}
			case OTHER -> new InsertPlan(dialect, insert, true);
		};
	}
}
