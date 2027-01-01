package com.mugsun.core.tx.outbox;

import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import com.mybatisflex.core.transaction.TransactionContext;
import com.mybatisflex.core.transaction.TransactionalManager;
import com.mybatisflex.spring.FlexTransactionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FlexTransactionOutboxTest {

	private final FlexTransactionManager manager = new FlexTransactionManager();
	private final TransactionTemplate tx = new TransactionTemplate(manager);
	private final OutboxRelay relay = mock(OutboxRelay.class);
	private DriverManagerDataSource database;
	private Connection keepAlive;
	private JdbcTemplate observer;
	private FlexDataSource flex;

	private void open(String mode) throws SQLException {
		database = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=" + mode);
		keepAlive = database.getConnection();
		observer = new JdbcTemplate(database);
		createTables(observer);
		flex = new FlexDataSource("a", database);
	}

	private void createTables(JdbcTemplate jdbc) {
		jdbc.execute("CREATE TABLE business (id VARCHAR(64) PRIMARY KEY)");
		jdbc.execute(new JdbcOutboxStore(jdbc).createTableDdl());
		jdbc.execute(new JdbcProcessedEventStore(jdbc).createTableDdl());
	}

	@AfterEach
	void close() throws SQLException {
		if (keepAlive != null) {
			keepAlive.close();
		}
		assertThat(TransactionContext.getXID()).isNull();
		assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
	}

	private void assertRows(JdbcTemplate jdbc, int count) {
		assertRows(jdbc, count, count);
	}

	private void assertRows(JdbcTemplate jdbc, int count, int processed) {
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM business", Integer.class)).isEqualTo(count);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isEqualTo(count);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isEqualTo(processed);
	}

	private void write(DataSource source, String id) {
		var jdbc = new JdbcTemplate(source);
		var template = new OutboxTemplate(new JdbcOutboxStore(jdbc), relay);
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(jdbc));
		assertThat(TransactionContext.getXID()).isNotBlank();
		try (var connection = flex.getConnection();
			 var insert = connection.prepareStatement("INSERT INTO business VALUES (?)")) {
			assertThat(connection.getAutoCommit()).isFalse();
			insert.setString(1, id);
			insert.executeUpdate();
		} catch (SQLException ex) {
			throw new AssertionError(ex);
		}
		assertThat(TransactionSynchronizationManager.getResource(source)).isNull();
		template.enqueue("a", "a", id, "v1");
		assertThat(guard.runOnce("g", id, () -> {})).isTrue();
		assertThat(TransactionSynchronizationManager.hasResource(source)).isFalse();
		assertThat(TransactionSynchronizationManager.hasResource(flex)).isFalse();
		assertRows(jdbc, 1);
		verify(relay, never()).triggerAsync();
	}

	@ParameterizedTest
	@ValueSource(strings = {"REGULAR", "PostgreSQL"})
	void commitMakesAllWritesVisibleBeforeRelayWakeup(String mode) throws SQLException {
		open(mode);
		doAnswer(invocation -> {
			assertRows(observer, 1);
			return null;
		}).when(relay).triggerAsync();
		tx.executeWithoutResult(status -> {
			write(flex, "a");
			assertRows(observer, 0);
		});
		assertRows(observer, 1);
		verify(relay).triggerAsync();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void rollbackLeavesNoEventOrDedupAndRetryExecutes(boolean exception) throws SQLException {
		open("PostgreSQL");
		if (exception) {
			assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
				write(flex, "a");
				throw new IllegalArgumentException("v1");
			})).isInstanceOf(IllegalArgumentException.class).hasMessage("v1");
		} else {
			tx.executeWithoutResult(status -> {
				write(flex, "a");
				status.setRollbackOnly();
			});
		}
		verify(relay, never()).triggerAsync();
		assertRows(observer, 0);
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(new JdbcTemplate(flex)));
		Runnable action = mock(Runnable.class);
		tx.executeWithoutResult(status -> assertThat(guard.runOnce("g", "a", action)).isTrue());
		verify(action).run();
	}

	@Test
	void cyclicDelegatesAndBrokenWrapperChecksDoNotEnlist() throws SQLException {
		open("REGULAR");
		var cycle = new DelegatingDataSource();
		cycle.setTargetDataSource(new DelegatingDataSource(cycle));
		var broken = mock(DataSource.class);
		when(broken.isWrapperFor(FlexDataSource.class))
			.thenThrow(new SQLException("v1"), new IllegalArgumentException("v1"));
		tx.executeWithoutResult(status -> {
			assertThat(OutboxTransaction.enlisted(cycle)).isFalse();
			assertThat(OutboxTransaction.enlisted(broken)).isFalse();
			assertThat(OutboxTransaction.enlisted(broken)).isFalse();
		});
		verify(broken, never()).getConnection();
	}

	@Test
	void failedWriteReleasesOnlyTheTemporaryBinding() throws SQLException {
		open("REGULAR");
		var jdbc = new JdbcTemplate(flex);
		var broken = new OutboxTemplate(new JdbcOutboxStore(jdbc, "missing_table"), relay);
		tx.executeWithoutResult(status -> {
			assertThatThrownBy(() -> broken.enqueue("a", "a", "a", "v1")).hasRootCauseInstanceOf(SQLException.class);
			assertThat(TransactionSynchronizationManager.hasResource(flex)).isFalse();
			write(flex, "a");
			status.setRollbackOnly();
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	private ApplicationContextRunner runner(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
		return new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunOutboxAutoConfiguration.class))
			.withBean(JdbcTemplate.class, () -> jdbc)
			.withBean(PlatformTransactionManager.class, () -> transactions)
			.withPropertyValues("mugsun.tx.outbox.enabled=true", "mugsun.tx.outbox.batch-size=1",
				"mugsun.tx.outbox.poll-interval-ms=60000");
	}

	@Test
	void configuredManagerCommitsClaimAndClearsXidBeforePublishing() throws SQLException {
		open("PostgreSQL");
		var jdbc = new JdbcTemplate(flex);
		var committed = new AtomicBoolean();
		var published = new CompletableFuture<Boolean>();
		var configured = new FlexTransactionManager() {
			@Override
			protected void doCommit(DefaultTransactionStatus status) {
				boolean claimed = TransactionContext.getXID() != null
					&& jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox WHERE status = 'PROCESSING'", Integer.class) == 1;
				super.doCommit(status);
				if (claimed) {
					committed.set(true);
				}
			}
		};
		runner(jdbc, configured)
			.withBean(OutboxPublisher.class, () -> event -> published.complete(committed.get()
				&& TransactionContext.getXID() == null && !TransactionSynchronizationManager.isActualTransactionActive()
				&& "PROCESSING".equals(observer.queryForObject("SELECT status FROM sys_tx_outbox", String.class))))
			.run(context -> {
				assertThat(context).hasNotFailed().hasSingleBean(OutboxRelay.class);
				context.getBean(OutboxTemplate.class).enqueueWithoutTransaction("a", "a", "a", "v1");
				assertThat(published.get(10, TimeUnit.SECONDS)).isTrue();
			});
	}

	@Test
	void standaloneStoreFallsBackToFlexForUnrelatedManager() throws SQLException {
		open("REGULAR");
		assertThat(OutboxTransaction.defaultTransactionManager(flex)).isInstanceOf(FlexTransactionManager.class);
		var store = new JdbcOutboxStore(new JdbcTemplate(flex), "sys_tx_outbox", true,
			new DataSourceTransactionManager(database));
		new OutboxTemplate(store, null).enqueueWithoutTransaction("a", "a", "a", "v1");
		assertThat(store.claimBatch("a", 1, Instant.now().plusSeconds(1), "tok-a")).hasSize(1);
		assertThat(observer.queryForObject("SELECT status FROM sys_tx_outbox", String.class)).isEqualTo("PROCESSING");
	}

	@Test
	void jdbcAutoConfigurationWorksWithoutFlex() throws Exception {
		open("REGULAR");
		var local = new DataSourceTransactionManager(database);
		try (var loader = new FilteredClassLoader("com.mybatisflex")) {
			runner(observer, local).withClassLoader(loader).run(context -> {
				assertThat(context).hasNotFailed().hasSingleBean(MugsunOutboxAutoConfiguration.class)
					.hasSingleBean(JdbcOutboxStore.class).hasSingleBean(JdbcProcessedEventStore.class);
				assertThat(OutboxTransaction.defaultTransactionManager(flex)).isInstanceOf(DataSourceTransactionManager.class);
				var template = context.getBean(OutboxTemplate.class);
				var guard = context.getBean(IdempotentConsumerGuard.class);
				new TransactionTemplate(local).executeWithoutResult(status -> {
					template.enqueue("a", "a", "a", "v1");
					assertThat(guard.runOnce("g", "a", () -> observer.update("INSERT INTO business VALUES ('a')"))).isTrue();
					assertThat(guard.runOnce("g", "a", () -> {})).isFalse();
				});
				assertRows(observer, 1);
				assertThat(context.getBean(OutboxStore.class).claimBatch("a", 1, Instant.now().plusSeconds(1), "tok-a"))
					.hasSize(1);
			});
		}
	}

	@Test
	void coreOnlyClasspathSupportsXidWithoutLoadingSpringAdapter() throws Exception {
		open("REGULAR");
		try (var loader = new FilteredClassLoader("com.mybatisflex.spring")) {
			runner(observer, new DataSourceTransactionManager(database)).withClassLoader(loader).run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(OutboxTransaction.manages(manager, flex)).isFalse();
				assertThat(OutboxTransaction.defaultTransactionManager(flex)).isInstanceOf(DataSourceTransactionManager.class);
				tx.executeWithoutResult(status -> assertThat(OutboxTransaction.enlisted(flex)).isTrue());
			});
		}
	}

	@Test
	void onlyTheEnlistedDataSourceIsAllowed() throws SQLException {
		open("REGULAR");
		tx.executeWithoutResult(status -> reject(database));
		new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> reject(flex));
		var nonJdbc = new AbstractPlatformTransactionManager() {
			@Override
			protected Object doGetTransaction() {
				return new Object();
			}

			@Override
			protected void doBegin(Object transaction, TransactionDefinition definition) {}

			@Override
			protected void doCommit(DefaultTransactionStatus status) {}

			@Override
			protected void doRollback(DefaultTransactionStatus status) {}
		};
		new TransactionTemplate(nonJdbc).executeWithoutResult(status -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
			reject(flex);
			reject(database);
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	private void rejectHolder(ConnectionHolder holder) {
		holder.setSynchronizedWithTransaction(true);
		TransactionSynchronizationManager.bindResource(flex, holder);
		try {
			reject(flex);
			reject(new TransactionAwareDataSourceProxy(flex));
			reject(new DelegatingDataSource(new DelegatingDataSource(flex)));
			assertThat(TransactionSynchronizationManager.getResource(flex)).isSameAs(holder);
		} finally {
			TransactionSynchronizationManager.unbindResource(flex);
		}
	}

	@Test
	void rawAndEmptyHoldersAreRejectedEvenWithAnExistingFlexConnection() throws SQLException {
		open("REGULAR");
		keepAlive.setAutoCommit(false);
		class EmptyHolder extends ConnectionHolder {
			EmptyHolder(Connection initial) {
				super(initial);
				setConnection(null);
			}

			@Override
			public Connection getConnection() {
				throw new AssertionError("empty holder");
			}
		}
		tx.executeWithoutResult(status -> {
			String xid = TransactionContext.getXID();
			assertThat(xid).isNotBlank();
			rejectHolder(new ConnectionHolder(keepAlive));
			assertThat(TransactionalManager.getConnection(xid, "a")).isNull();
			new JdbcTemplate(new DelegatingDataSource(flex)).queryForObject("SELECT 1", Integer.class);
			assertThat(TransactionalManager.getConnection(xid, "a")).isNotNull();
			rejectHolder(new ConnectionHolder(keepAlive));
			rejectHolder(new EmptyHolder(keepAlive));
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	@Test
	void ambiguousWrappersCannotProveConnectionOwnership() throws SQLException {
		open("REGULAR");
		var first = mock(Connection.class);
		var second = mock(Connection.class);
		when(first.isWrapperFor(Connection.class)).thenReturn(true);
		when(second.isWrapperFor(Connection.class)).thenReturn(true);
		when(first.unwrap(Connection.class)).thenReturn(second);
		when(second.unwrap(Connection.class)).thenReturn(first);
		var broken = mock(Connection.class);
		when(broken.isWrapperFor(Connection.class)).thenReturn(true);
		when(broken.unwrap(Connection.class)).thenThrow(new SQLException("v1"));
		DataSource opaque = mock(DataSource.class);
		when(opaque.isWrapperFor(FlexDataSource.class)).thenReturn(true);
		when(opaque.unwrap(FlexDataSource.class)).thenThrow(new SQLException("v1"));
		tx.executeWithoutResult(status -> {
			new JdbcTemplate(new DelegatingDataSource(flex)).queryForObject("SELECT 1", Integer.class);
			var expected = TransactionalManager.getConnection(TransactionContext.getXID(), "a");
			assertThat(expected).isNotNull();
			assertThat(FlexTransactionSupport.isEnlistedHolder(flex, null)).isFalse();
			assertThat(FlexTransactionSupport.isEnlistedHolder(opaque, new ConnectionHolder(expected))).isFalse();
			rejectHolder(new ConnectionHolder(first));
			rejectHolder(new ConnectionHolder(broken));
		});
		verify(opaque, never()).getConnection();
		assertRows(observer, 0);
	}

	@Test
	void suspendedFlexConnectionCannotJoinRequiresNew() throws SQLException {
		open("REGULAR");
		tx.executeWithoutResult(outer -> {
			new JdbcTemplate(flex).queryForObject("SELECT 1", Integer.class);
			var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(flex);
			var stale = new ConnectionHolder(holder.getConnection());
			String outerXid = TransactionContext.getXID();
			requiresNew(inner -> {
				String xid = TransactionContext.getXID();
				assertThat(xid).isNotEqualTo(outerXid);
				new JdbcTemplate(new DelegatingDataSource(flex)).queryForObject("SELECT 1", Integer.class);
				assertThat(TransactionalManager.getConnection(xid, "a")).isNotNull();
				rejectHolder(stale);
			});
			assertThat(TransactionContext.getXID()).isEqualTo(outerXid);
			new JdbcTemplate(flex).queryForObject("SELECT 1", Integer.class);
			assertThat(OutboxTransaction.enlisted(flex)).isTrue();
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	@Test
	void alreadyBoundTargetCanBeUsedThroughDelegates() throws SQLException {
		open("REGULAR");
		var jdbc = new JdbcTemplate(flex);
		tx.executeWithoutResult(status -> {
			jdbc.update("INSERT INTO business VALUES ('a')");
			var target = TransactionSynchronizationManager.getResource(flex);
			var template = new OutboxTemplate(new JdbcOutboxStore(new JdbcTemplate(wrapped("delegate"))), relay);
			var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(new JdbcTemplate(wrapped("aware"))));
			template.enqueue("a", "a", "a", "v1");
			assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
			assertThat(TransactionSynchronizationManager.getResource(flex)).isSameAs(target);
			assertRows(jdbc, 1);
			status.setRollbackOnly();
		});
		assertRows(observer, 0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"REGULAR", "PostgreSQL"})
	void concurrentConsumersRunOnlyOneAction(String mode) throws Exception {
		open(mode);
		OutboxTransactionRace.verifyGuard(new JdbcTemplate(flex), tx);
	}

	@Test
	void claimAfterJdbcWriteRollsBackWithCaller() throws SQLException {
		open("PostgreSQL");
		var jdbc = new JdbcTemplate(flex);
		var store = new JdbcOutboxStore(jdbc);
		new OutboxTemplate(store, null).enqueueWithoutTransaction("a", "a", "a", "v1");
		String query = "SELECT status FROM sys_tx_outbox";
		tx.executeWithoutResult(status -> {
			jdbc.update("INSERT INTO business VALUES ('a')");
			assertThat(store.claimBatch("a", 1, Instant.now().plusSeconds(1), "tok-a")).hasSize(1);
			assertThat(jdbc.queryForObject(query, String.class)).isEqualTo("PROCESSING");
			assertThat(observer.queryForObject(query, String.class)).isEqualTo("PENDING");
			status.setRollbackOnly();
		});
		assertThat(observer.queryForObject(query, String.class)).isEqualTo("PENDING");
		assertThat(observer.queryForObject("SELECT COUNT(*) FROM business", Integer.class)).isZero();
	}

	@Test
	void selectedDataSourceKeyMustMatchTheBoundConnection() throws SQLException {
		open("REGULAR");
		var other = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID());
		try (var otherKeepAlive = other.getConnection()) {
			var second = new JdbcTemplate(other);
			createTables(second);
			flex.addDataSource("b", other);
			var jdbc = new JdbcTemplate(flex);
			DataSourceKey.use("b");
			try {
				tx.executeWithoutResult(status -> {
					jdbc.update("INSERT INTO business VALUES ('a')");
					new OutboxTemplate(new JdbcOutboxStore(jdbc), relay).enqueue("a", "a", "a", "v1");
					var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(jdbc));
					assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
					assertThat(TransactionalManager.getConnection(TransactionContext.getXID(), "b")).isNotNull();
					assertRows(jdbc, 1);
					status.setRollbackOnly();
				});
			} finally {
				DataSourceKey.clear();
			}
			assertRows(second, 0);
			tx.executeWithoutResult(status -> {
				jdbc.queryForObject("SELECT 1", Integer.class);
				assertThat(OutboxTransaction.enlisted(flex)).isTrue();
				DataSourceKey.use("b");
				try {
					reject(flex);
					new JdbcTemplate(new DelegatingDataSource(flex)).queryForObject("SELECT 1", Integer.class);
					assertThat(TransactionalManager.getConnection(TransactionContext.getXID(), "b")).isNotNull();
					reject(flex);
				} finally {
					DataSourceKey.clear();
				}
				assertThat(OutboxTransaction.enlisted(flex)).isTrue();
			});
			assertRows(second, 0);
			assertRows(observer, 0);
			verify(relay, never()).triggerAsync();
		}
	}

	@Test
	void transactionAwareProxyHonorsTheTargetsJdbcTransaction() throws SQLException {
		open("REGULAR");
		var aware = new TransactionAwareDataSourceProxy(database);
		var jdbc = new JdbcTemplate(aware);
		new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
			new OutboxTemplate(new JdbcOutboxStore(jdbc), relay).enqueue("a", "a", "a", "v1");
			var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(jdbc));
			assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
			status.setRollbackOnly();
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	private void requiresNew(Consumer<TransactionStatus> work) {
		var inner = new TransactionTemplate(manager);
		inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		inner.executeWithoutResult(work);
	}

	@Test
	void completionRejectsFirstWritesButAllowsANewTransactionAfterCommit() throws SQLException {
		open("REGULAR");
		var before = new AtomicBoolean();
		var after = new AtomicBoolean();
		tx.executeWithoutResult(status ->
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void beforeCompletion() {
					reject(flex);
					before.set(true);
				}

				@Override
				public void afterCommit() {
					reject(flex);
					requiresNew(inner -> write(flex, "a"));
				}

				@Override
				public void afterCompletion(int completion) {
					reject(flex);
					after.set(true);
				}
			}));
		assertThat(before.get()).isTrue();
		assertThat(after.get()).isTrue();
		assertRows(observer, 1);
		verify(relay).triggerAsync();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void requiresNewIsolatesRollbackAndWakeup(boolean rollbackInner) throws SQLException {
		open("PostgreSQL");
		tx.executeWithoutResult(outer -> {
			String xid = TransactionContext.getXID();
			write(flex, "a");
			requiresNew(inner -> {
				assertThat(TransactionContext.getXID()).isNotEqualTo(xid);
				write(flex, "v1");
				if (rollbackInner) {
					inner.setRollbackOnly();
				}
			});
			assertThat(TransactionContext.getXID()).isEqualTo(xid);
			if (!rollbackInner) {
				outer.setRollbackOnly();
			}
		});
		String id = rollbackInner ? "a" : "v1";
		assertThat(observer.queryForList("SELECT id FROM business", String.class)).containsExactly(id);
		assertThat(observer.queryForList("SELECT aggregate_id FROM sys_tx_outbox", String.class)).containsExactly(id);
		assertThat(observer.queryForList("SELECT event_id FROM sys_tx_processed_event", String.class)).containsExactly(id);
		verify(relay).triggerAsync();
	}

	private DataSource wrapped(String kind) {
		return switch (kind) {
			case "direct" -> flex;
			case "cglib" -> {
				var factory = new ProxyFactory(flex);
				factory.setProxyTargetClass(true);
				yield (DataSource) factory.getProxy();
			}
			case "delegate" -> new DelegatingDataSource(new DelegatingDataSource(flex));
			case "aware" -> new TransactionAwareDataSourceProxy(flex);
			case "nested" -> new DelegatingDataSource(new TransactionAwareDataSourceProxy(flex));
			case "timeout" -> new DelegatingDataSource(flex) {
				@Override
				public Connection getConnection() throws SQLException {
					Connection target = super.getConnection();
					return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
						new Class<?>[]{Connection.class}, (proxy, method, args) -> {
							try {
								Object value = method.invoke(target, args);
								if (value instanceof Statement statement) {
									statement.setQueryTimeout(30);
								}
								return value;
							} catch (InvocationTargetException ex) {
								throw ex.getCause();
							}
						});
				}
			};
			case "jdk" -> (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
					if ("isWrapperFor".equals(method.getName()) && args[0] == FlexDataSource.class) {
						return true;
					}
					if ("unwrap".equals(method.getName()) && args[0] == FlexDataSource.class) {
						return flex;
					}
					try {
						return method.invoke(flex, args);
					} catch (InvocationTargetException ex) {
						throw ex.getCause();
					}
				});
			default -> throw new IllegalArgumentException(kind);
		};
	}

	@ParameterizedTest
	@ValueSource(strings = {"direct", "cglib", "delegate", "aware", "nested", "jdk", "timeout"})
	void priorJdbcWriteSharesTheFlexTransactionOnRollbackAndCommit(String kind) throws SQLException {
		open("REGULAR");
		DataSource source = wrapped(kind);
		var jdbc = new JdbcTemplate(source);
		var template = new OutboxTemplate(new JdbcOutboxStore(jdbc), relay);
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(jdbc));
		for (boolean rollback : new boolean[]{true, false}) {
			tx.executeWithoutResult(status -> {
				jdbc.update("INSERT INTO business VALUES ('a')");
				Object holder = TransactionSynchronizationManager.getResource(source);
				assertThat(holder).isInstanceOf(ConnectionHolder.class);
				template.enqueue("a", "a", "a", "v1");
				assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
				jdbc.update("INSERT INTO business VALUES ('b')");
				template.enqueue("a", "a", "b", "v1");
				assertThat(guard.runOnce("g", "a", () -> {})).isFalse();
				assertThat(TransactionSynchronizationManager.getResource(source)).isSameAs(holder);
				assertRows(jdbc, 2, 1);
				assertRows(observer, 0);
				verify(relay, never()).triggerAsync();
				if (rollback) {
					status.setRollbackOnly();
				}
			});
			assertRows(observer, rollback ? 0 : 2, rollback ? 0 : 1);
			verify(relay, times(rollback ? 0 : 2)).triggerAsync();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"cglib", "delegate", "aware", "nested", "jdk"})
	void wrappedDataSourcesParticipateInRollback(String kind) throws SQLException {
		open("PostgreSQL");
		DataSource source = wrapped(kind);
		assertThat(OutboxTransaction.manages(manager, source)).isTrue();
		tx.executeWithoutResult(status -> {
			write(source, "a");
			status.setRollbackOnly();
		});
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}

	private Connection spyConnection() throws SQLException {
		Connection physical = spy(database.getConnection());
		flex = new FlexDataSource("a", new DelegatingDataSource(database) {
			@Override
			public Connection getConnection() throws SQLException {
				return TransactionContext.getXID() == null ? super.getConnection() : physical;
			}
		});
		return physical;
	}

	@Test
	void regularDuplicateRollsBackOnlyTheSavepointAndTransactionStaysUsable() throws SQLException {
		open("REGULAR");
		Connection physical = spyConnection();
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(new JdbcTemplate(flex)));
		var action = mock(Runnable.class);
		tx.executeWithoutResult(status -> {
			assertThat(guard.runOnce("g", "a", action)).isTrue();
			assertThat(guard.runOnce("g", "a", action)).isFalse();
			assertThat(guard.runOnce("g", "v1", () -> {})).isTrue();
		});
		verify(action).run();
		verify(physical).rollback(any(Savepoint.class));
		verify(physical, never()).rollback();
		assertThat(observer.queryForList("SELECT event_id FROM sys_tx_processed_event", String.class))
			.containsExactlyInAnyOrder("a", "v1");
	}

	@Test
	void cannotReportDuplicateWhenFlexCannotExposeTheSavepointConnection() throws SQLException {
		open("REGULAR");
		Connection physical = spyConnection();
		doReturn(false).when(physical).isWrapperFor(Connection.class);
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(new JdbcTemplate(flex)));
		tx.executeWithoutResult(status -> {
			assertThatThrownBy(() -> OutboxTransaction.unwrapSavepointConnection(flex.getConnection()))
				.isInstanceOf(SQLException.class).hasMessageContaining("保存点");
			assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
			assertThatThrownBy(() -> guard.runOnce("g", "a", () -> {}))
				.isInstanceOf(DataAccessException.class).satisfies(error ->
					assertThat(error.getCause().getSuppressed()).anyMatch(ex -> ex instanceof SQLException
						&& ex.getMessage().contains("保存点")));
			status.setRollbackOnly();
		});
		assertRows(observer, 0);
	}

	private void reject(DataSource source) {
		var jdbc = new JdbcTemplate(source);
		var template = new OutboxTemplate(new JdbcOutboxStore(jdbc), relay);
		var guard = new IdempotentConsumerGuard(new JdbcProcessedEventStore(jdbc));
		assertThatThrownBy(() -> template.enqueue("a", "a", "a", "v1")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> guard.runOnce("g", "a", () -> {})).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void rawFlexTransactionDoesNotAllowSpringWritesOrImmediateRelay() throws SQLException {
		open("REGULAR");
		String xid = TransactionalManager.startTransactional();
		try {
			assertThat(OutboxTransaction.enlisted(flex)).isTrue();
			reject(flex);
			var template = new OutboxTemplate(new JdbcOutboxStore(new JdbcTemplate(flex)), relay);
			assertThatThrownBy(() -> template.enqueueWithoutTransaction("a", "a", "a", "v1"))
				.isInstanceOf(IllegalStateException.class);
		} finally {
			TransactionalManager.rollback(xid);
		}
		assertRows(observer, 0);
		verify(relay, never()).triggerAsync();
	}
}
