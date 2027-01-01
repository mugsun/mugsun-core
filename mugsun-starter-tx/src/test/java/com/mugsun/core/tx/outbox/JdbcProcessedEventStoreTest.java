package com.mugsun.core.tx.outbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcProcessedEventStoreTest {

	private final Connection connection = mock(Connection.class);
	private final PreparedStatement statement = mock(PreparedStatement.class);

	private JdbcProcessedEventStore storeFor(String product) throws SQLException {
		DataSource source = mock(DataSource.class);
		DatabaseMetaData metadata = mock(DatabaseMetaData.class);
		when(source.getConnection()).thenReturn(connection);
		when(connection.getMetaData()).thenReturn(metadata);
		when(metadata.getDatabaseProductName()).thenReturn(product);
		when(connection.prepareStatement(anyString())).thenReturn(statement);
		return new JdbcProcessedEventStore(new JdbcTemplate(source), "processed");
	}

	@Test
	void unsupportedSavepointReleaseDoesNotHideSuccessOrDuplicate() throws Exception {
		var store = storeFor("Generic");
		Savepoint point = mock(Savepoint.class);
		when(connection.getAutoCommit()).thenReturn(false);
		when(connection.setSavepoint()).thenReturn(point);
		doThrow(new SQLFeatureNotSupportedException()).when(connection).releaseSavepoint(point);
		when(statement.executeUpdate()).thenReturn(1).thenThrow(new SQLException("duplicate", "23505")).thenReturn(1);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isTrue();
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		assertThat(store.tryMarkProcessed("g", "b", Instant.EPOCH)).isTrue();
		verify(connection, times(3)).setSavepoint();
		verify(connection, times(3)).releaseSavepoint(point);
		verify(connection).rollback(point);
		verify(connection, never()).rollback();
	}

	@Test
	void cleanupCannotMaskDuplicateOrReplaceConstraintFailure() throws Exception {
		var store = storeFor("Generic");
		var point = mock(Savepoint.class);
		when(connection.setSavepoint()).thenReturn(point);
		var cleanup = new SQLException("cleanup");
		doThrow(cleanup).when(connection).releaseSavepoint(point);
		var primary = new SQLException("foreign key", "23503");
		when(statement.executeUpdate()).thenReturn(0).thenThrow(new SQLException("duplicate", "23505")).thenThrow(primary);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		assertThatThrownBy(() -> store.tryMarkProcessed("g", "b", Instant.EPOCH))
			.isInstanceOf(DataIntegrityViolationException.class).hasCause(primary);
		assertThat(primary.getSuppressed()).containsExactly(cleanup);
		verify(connection, times(2)).rollback(point);
	}

	@Test
	void failedRollbackCannotBeTreatedAsSuccessfulDeduplication() throws Exception {
		var store = storeFor("Generic");
		var point = mock(Savepoint.class);
		when(connection.setSavepoint()).thenReturn(point);
		var failure = new SQLException("rollback");
		doThrow(failure).when(connection).rollback(point);
		var duplicate = new SQLException("duplicate", "23505");
		when(statement.executeUpdate()).thenThrow(duplicate);
		assertThatThrownBy(() -> store.tryMarkProcessed("g", "a", Instant.EPOCH))
			.hasCause(duplicate);
		assertThat(duplicate.getSuppressed()).containsExactly(failure);
		verify(connection, never()).releaseSavepoint(point);
	}

	@ParameterizedTest
	@ValueSource(ints = {2601, 2627})
	void sqlServerDuplicateCodesWorkWithoutSqlState(int code) throws Exception {
		var store = storeFor("Microsoft SQL Server");
		var duplicate = new SQLException("duplicate", null, code);
		assertThat(JdbcDialect.SQL_SERVER.duplicateKey(duplicate)).isTrue();
		assertThat(JdbcDialect.ORACLE.duplicateKey(duplicate)).isFalse();
		when(statement.executeUpdate()).thenThrow(duplicate).thenReturn(1);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		assertThat(store.tryMarkProcessed("g", "b", Instant.EPOCH)).isTrue();
	}

	@Test
	void otherConstraintFailuresAreNotReportedAsDuplicates() throws Exception {
		var store = storeFor("Generic");
		when(connection.getAutoCommit()).thenReturn(true);
		when(statement.executeUpdate()).thenThrow(new SQLException("foreign key", "23503"));
		assertThatThrownBy(() -> store.tryMarkProcessed("g", "a", Instant.EPOCH))
			.isInstanceOf(DataIntegrityViolationException.class);
		verify(connection, never()).setSavepoint();
	}

	@ParameterizedTest
	@CsvSource({
		"PostgreSQL,pg", "openGauss,pg", "KingbaseES,pg", "MySQL,mysql", "MariaDB,mysql",
		"Oracle,oracle", "DM DBMS,oracle", "Microsoft SQL Server,sqlserver"
	})
	void nativeInsertIsLazyAtomicAndUsesTheUpdateCount(String product, String dialect) throws Exception {
		var store = storeFor(product);
		verify(connection, never()).getMetaData();
		when(statement.executeUpdate()).thenReturn(1, 0);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isTrue();
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		String columns = " (consumer_group, event_id, processed_at)";
		String match = " ON (t.consumer_group = s.consumer_group AND t.event_id = s.event_id)"
			+ " WHEN NOT MATCHED THEN INSERT" + columns + " VALUES (s.consumer_group, s.event_id, s.processed_at)";
		String sql = switch (dialect) {
			case "pg" -> "INSERT INTO processed" + columns + " VALUES (?, ?, ?)"
				+ " ON CONFLICT (consumer_group, event_id) DO NOTHING";
			case "mysql" -> "INSERT INTO processed" + columns + " VALUES (?, ?, ?)";
			case "oracle" -> "MERGE INTO processed t USING"
				+ " (SELECT ? consumer_group, ? event_id, ? processed_at FROM DUAL) s" + match;
			case "sqlserver" -> "MERGE INTO processed WITH (HOLDLOCK) AS t USING (VALUES (?, ?, ?)) AS s"
				+ columns + match + ";";
			default -> throw new AssertionError(dialect);
		};
		verify(connection).getMetaData();
		verify(connection, times(2)).prepareStatement(sql);
		verify(connection, times("oracle".equals(dialect) ? 2 : 0)).setSavepoint();
		verify(statement, times(2)).setString(1, "g");
		verify(statement, times(2)).setString(2, "a");
		verify(statement, times(2)).setTimestamp(3, Timestamp.from(Instant.EPOCH));
	}

	@ParameterizedTest
	@CsvSource({"Oracle,1,23000", "DM DBMS,-6602,23000", "DM DBMS,6602,23000", "DM DBMS,0,23505"})
	void concurrentMergeDuplicateRollsBackOnlyTheStatement(String product, int code, String state) throws Exception {
		var store = storeFor(product);
		var point = mock(Savepoint.class);
		when(connection.setSavepoint()).thenReturn(point);
		doThrow(new SQLException("Unsupported feature")).when(connection).releaseSavepoint(point);
		var foreignKey = new SQLException("foreign key", "23000", 2291);
		when(statement.executeUpdate()).thenThrow(new SQLException("duplicate", state, code))
			.thenReturn(1).thenThrow(foreignKey);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		verify(connection).rollback(point);
		assertThat(store.tryMarkProcessed("g", "b", Instant.EPOCH)).isTrue();
		assertThatThrownBy(() -> store.tryMarkProcessed("g", "c", Instant.EPOCH))
			.isInstanceOf(DataIntegrityViolationException.class).hasCause(foreignKey);
		verify(connection, never()).releaseSavepoint(point);
		verify(connection, times(2)).rollback(point);
		verify(connection, never()).rollback();
	}

	@ParameterizedTest
	@ValueSource(strings = {"MySQL", "MariaDB"})
	void mysqlInsertDoesNotDependOnFoundRows(String product) throws Exception {
		var store = storeFor(product);
		when(statement.executeUpdate()).thenReturn(1).thenThrow(new SQLException("duplicate", "23000", 1062))
			.thenReturn(1);
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isTrue();
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		assertThat(store.tryMarkProcessed("g", "b", Instant.EPOCH)).isTrue();
		verify(connection, times(3)).prepareStatement(
			"INSERT INTO processed (consumer_group, event_id, processed_at) VALUES (?, ?, ?)");
	}

	@Test
	void springDuplicateFromMergeIsNotReportedAsFailure() throws Exception {
		var store = storeFor("Oracle");
		var point = mock(Savepoint.class);
		when(connection.setSavepoint()).thenReturn(point);
		when(statement.executeUpdate()).thenThrow(new DuplicateKeyException("duplicate"));
		assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
		verify(connection).rollback(point);
	}

	@Test
	void nullTimestampFailsBeforeAnyDatabaseAccess() throws Exception {
		var store = storeFor("Generic");
		assertThatThrownBy(() -> store.tryMarkProcessed("g", "a", null))
			.isInstanceOf(NullPointerException.class).hasMessage("processedAt must not be null");
		verify(connection, never()).getMetaData();
	}

	@Test
	void invalidIdentifiersAreRejectedByGuardAndStoreBeforeAnyDatabaseAccess() throws Exception {
		var store = storeFor("MySQL");
		var guard = new IdempotentConsumerGuard((group, id, time) -> true);
		String prefix = "a".repeat(64);
		for (String value : new String[] {null, "", " ", prefix + "x", prefix + "y"}) {
			assertThatThrownBy(() -> store.tryMarkProcessed(value, "a", Instant.EPOCH))
				.isInstanceOf(IllegalArgumentException.class);
			assertThatThrownBy(() -> store.tryMarkProcessed("g", value, Instant.EPOCH))
				.isInstanceOf(IllegalArgumentException.class);
			assertThatThrownBy(() -> guard.runOnce(value, "a", () -> {})).isInstanceOf(IllegalArgumentException.class);
			assertThatThrownBy(() -> guard.runOnce("g", value, () -> {})).isInstanceOf(IllegalArgumentException.class);
		}
		verify(connection, never()).getMetaData();
	}

	@Test
	void h2PostgresModeKeepsDuplicateAndLaterWritesInOneTransaction() {
		var source = new DriverManagerDataSource("jdbc:h2:mem:processed_pg;MODE=PostgreSQL");
		var jdbc = new JdbcTemplate(source);
		var store = new JdbcProcessedEventStore(jdbc);
		new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
			jdbc.execute(store.createTableDdl());
			assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isTrue();
			assertThat(store.tryMarkProcessed("g", "a", Instant.EPOCH)).isFalse();
			assertThat(store.tryMarkProcessed("g", "b", Instant.EPOCH)).isTrue();
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isEqualTo(2);
			var guard = new IdempotentConsumerGuard(store);
			String boundary = "a".repeat(64);
			assertThat(guard.runOnce(boundary, boundary, () -> {})).isTrue();
			assertThat(guard.runOnce(boundary, boundary, () -> {})).isFalse();
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"REGULAR", "PostgreSQL"})
	void bothTransactionsCommitAfterRacingForOneEvent(String mode) throws Exception {
		var source = new DriverManagerDataSource("jdbc:h2:mem:race_" + mode + ";MODE=" + mode);
		var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
		transactions.setTimeout(30);
		try (var keepAlive = source.getConnection()) {
			OutboxTransactionRace.verifyGuard(new JdbcTemplate(source), transactions);
		}
	}
}
