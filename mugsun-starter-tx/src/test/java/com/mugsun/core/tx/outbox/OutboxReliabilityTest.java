package com.mugsun.core.tx.outbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxReliabilityTest {

	private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
	private final DriverManagerDataSource source = new DriverManagerDataSource(
		"jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
	private final JdbcTemplate jdbc = new JdbcTemplate(source);
	// 与固定 START 和 MutableClock 共用时间轴，数据库时钟测试单独使用默认存储。
	private final JdbcOutboxStore store = new JdbcOutboxStore(jdbc, "sys_tx_outbox", false);
	private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
	private final OutboxRelayTest.MutableClock clock = new OutboxRelayTest.MutableClock(START);

	@BeforeEach
	void createTables() {
		jdbc.execute(store.createTableDdl());
		store.createIndexesDdl().forEach(jdbc::execute);
	}

	@AfterEach
	void closeDatabase() {
		jdbc.execute("SHUTDOWN");
	}

	private void insert(String id) {
		store.insert(new OutboxEvent(id, "topic", "", "", "", "", "{}", Map.of(),
			OutboxStatus.PENDING, 0, START, START, ""));
	}

	private String status(String id) {
		return jdbc.queryForObject("SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, id);
	}

	@Test
	void legacyStoreUsesOnlyVoidCallbacksForSuccessRetryAndDeadLetter() {
		List<String> calls = new ArrayList<>();
		OutboxStore legacy = new OutboxStore() {
			@Override
			public void insert(OutboxEvent event) {
				store.insert(event);
			}

			@Override
			public List<OutboxEvent> claimBatch(String worker, int limit, Instant now) {
				return store.claimBatch(worker, limit, now);
			}

			@Override
			public void markSent(String id, String worker, Instant sentAt) {
				calls.add("sent");
				store.markSent(id, worker, sentAt);
			}

			@Override
			public void markRetry(String id, String worker, int count, Instant at, String error) {
				calls.add("retry");
				store.markRetry(id, worker, count, at, error);
			}

			@Override
			public void markDead(String id, String worker, int count, String error) {
				calls.add("dead");
				store.markDead(id, worker, count, error);
			}

			@Override
			public int resetStaleProcessing(Instant cutoff, Instant now) {
				return store.resetStaleProcessing(cutoff, now);
			}
		};
		insert("a");
		insert("b");
		var relay = new OutboxRelay(legacy, event -> {
			if ("b".equals(event.id())) {
				throw new IllegalStateException("offline");
			}
		}, "w", 2, 1, 50, 1000, 1000, clock);
		assertThat(relay.pollOnce()).isOne();
		clock.advanceMillis(51);
		assertThat(relay.pollOnce()).isZero();
		assertThat(calls).containsExactly("sent", "retry", "dead");
		assertThat(status("a")).isEqualTo("SENT");
		assertThat(status("b")).isEqualTo("DEAD");
	}

	@Test
	void leaseExpiryReturnsEntireTailWithoutSpendingEitherBudget() {
		List<String> sent = new ArrayList<>();
		List.of("a", "b", "c").forEach(this::insert);
		OutboxRelay relay = new OutboxRelay(store, event -> {
			sent.add(event.id());
			if ("a".equals(event.id())) {
				clock.advanceMillis(1000);
			}
		}, "w", 3, 0, 50, 1000, 1000, clock);
		assertThat(relay.pollOnce()).isOne();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox WHERE status = 'PENDING'"
			+ " AND locked_by IS NULL AND locked_at IS NULL AND claim_token IS NULL"
			+ " AND retry_count = 0 AND lease_recovery_count = 0", Integer.class)).isEqualTo(2);
		assertThat(relay.pollOnce()).isEqualTo(2);
		assertThat(sent).containsExactly("a", "b", "c");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void sameWorkerReclaimFencesEveryStaleOperation(boolean legacyTable) {
		if (legacyTable) {
			jdbc.execute("ALTER TABLE sys_tx_outbox DROP COLUMN claim_token");
			jdbc.execute("ALTER TABLE sys_tx_outbox DROP COLUMN lease_recovery_count");
		}
		insert("a");
		String worker = "w".repeat(160);
		assertThat(store.claimBatch(worker, 1, START, "tok-a")).hasSize(1);
		assertThat(jdbc.queryForObject("SELECT locked_by FROM sys_tx_outbox", String.class)).hasSizeLessThanOrEqualTo(64);
		assertThat(store.resetStaleProcessing(START, START, 0, 2)).isOne();
		assertThat(store.claimBatch(worker, 1, START, "tok-b")).singleElement()
			.satisfies(event -> assertThat(event.retryCount()).isZero());
		Instant cutoff = START.minusSeconds(1);
		assertThat(store.isClaimedBy("a", worker, "tok-a", cutoff)).isFalse();
		assertThat(store.tryMarkSent("a", worker, START)).isFalse();
		assertThat(store.tryMarkSent("a", worker, "tok-a", START)).isFalse();
		assertThat(store.tryMarkRetry("a", worker, "tok-a", 1, START, "err")).isFalse();
		assertThat(store.tryMarkDead("a", worker, "tok-a", 1, "err")).isFalse();
		assertThat(store.releaseClaim("a", worker, "tok-a", START)).isFalse();
		assertThat(store.isClaimedBy("a", worker, "tok-b", cutoff)).isTrue();
		assertThat(store.tryMarkSent("a", worker, "tok-b", START)).isTrue();
		assertThat(status("a")).isEqualTo("SENT");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void legacyCloudTableRequiresAllContentFieldsAndPreservesLongWorkerIdentity(boolean databaseClock) {
		jdbc.execute("DROP TABLE sys_tx_outbox");
		jdbc.execute("""
			CREATE TABLE sys_tx_outbox (
				id VARCHAR(64) PRIMARY KEY, topic VARCHAR(128) NOT NULL, tag VARCHAR(64) NOT NULL,
				aggregate_type VARCHAR(64) NOT NULL, aggregate_id VARCHAR(128) NOT NULL,
				tenant_id VARCHAR(64) NOT NULL, payload TEXT NOT NULL, headers TEXT NOT NULL,
				status VARCHAR(16) NOT NULL, retry_count INT NOT NULL DEFAULT 0, next_retry_at TIMESTAMP NOT NULL,
				locked_by VARCHAR(64), locked_at TIMESTAMP, created_at TIMESTAMP NOT NULL,
				sent_at TIMESTAMP, last_error VARCHAR(1024) NOT NULL
			)
			""");
		String worker = "w".repeat(256);
		var store = databaseClock ? new JdbcOutboxStore(jdbc) : this.store;
		OutboxEvent event = new OutboxTemplate(store, null)
			.enqueueWithoutTransaction("topic", null, null, null, null, null);
		String id = event.id();
		Instant now = databaseClock ? store.databaseNow() : event.createdAt().plusSeconds(1);
		assertThat(store.claimBatch(worker, 1, now, "tok-a")).extracting(OutboxEvent::id).containsExactly(id);
		assertThat(jdbc.queryForObject("SELECT LENGTH(locked_by) FROM sys_tx_outbox", Integer.class))
			.isBetween(1, 64);
		assertThat(store.releaseClaim(id, worker + "x", "tok-a", now)).isFalse();
		assertThat(store.releaseClaim(id, worker, "tok-a", now)).isTrue();
		assertThat(store.claimBatch(worker, 1, now, "tok-b")).hasSize(1);
		assertThat(store.tryMarkRetry(id, worker, "tok-b", 1, now, null)).isTrue();
		assertThat(store.claimBatch(worker, 1, now)).singleElement().satisfies(row -> {
			assertThat(row.retryCount()).isOne();
			assertThat(row.lastError()).isEmpty();
			assertThat(row.headers()).isEmpty();
		});
		assertThat(store.tryMarkSent(id, worker + "x", now)).isFalse();
		store.markSent(id, worker, now);
		assertThat(status(id)).isEqualTo("SENT");
		assertThat(jdbc.queryForObject("SELECT last_error FROM sys_tx_outbox", String.class)).isEmpty();
	}

	@Test
	void nanosecondInstantTruncatesToMicrosSoImmediateReclaimNeverMisses() {
		// Linux JDK 25 Instant.now() 可产生 9 位纳秒（>=500ns），写入 TIMESTAMP(6) 不能进位导致立即认领落空
		Instant nanoNow = Instant.parse("2026-01-01T00:00:01.123456999Z");
		insert("nano-1");
		assertThat(store.claimBatch("w1", 1, nanoNow, "tok-a")).extracting(OutboxEvent::id).containsExactly("nano-1");
		assertThat(store.releaseClaim("nano-1", "w1", "tok-a", nanoNow)).isTrue();
		assertThat(store.claimBatch("w2", 1, nanoNow, "tok-b")).extracting(OutboxEvent::id).containsExactly("nano-1");
		assertThat(store.tryMarkRetry("nano-1", "w2", "tok-b", 1, nanoNow, "retry")).isTrue();
		assertThat(store.claimBatch("w3", 1, nanoNow, "tok-c")).extracting(OutboxEvent::id).containsExactly("nano-1");
	}

	@Test
	void poisonRowsAreQuarantinedIndividuallyWhileHealthyRowsProceed() {
		for (String name : List.of("next_retry_at", "created_at", "topic")) {
			jdbc.execute("ALTER TABLE sys_tx_outbox ALTER COLUMN " + name + " DROP NOT NULL");
		}
		List.of("a", "b", "c", "d", "e", "f", "g").forEach(this::insert);
		jdbc.update("UPDATE sys_tx_outbox SET topic = ' ' WHERE id = 'a'");
		jdbc.update("UPDATE sys_tx_outbox SET topic = NULL WHERE id = 'b'");
		jdbc.update("UPDATE sys_tx_outbox SET retry_count = -1 WHERE id = 'c'");
		jdbc.update("UPDATE sys_tx_outbox SET status = 'BAD' WHERE id = 'd'");
		jdbc.update("UPDATE sys_tx_outbox SET next_retry_at = NULL WHERE id = 'e'");
		jdbc.update("UPDATE sys_tx_outbox SET created_at = NULL WHERE id = 'f'");
		assertThat(store.claimBatch("w", 10, START, "tok-a")).extracting(OutboxEvent::id).containsExactly("g");
		assertThat(store.quarantinedCount()).isEqualTo(6);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox WHERE status = 'DEAD'"
			+ " AND locked_by IS NULL AND locked_at IS NULL AND claim_token IS NULL AND last_error <> ''",
			Integer.class)).isEqualTo(6);
		assertThat(store.claimBatch("w", 10, START)).isEmpty();
		assertThat(store.quarantinedCount()).isEqualTo(6);
	}

	@Test
	void noRelayStillRequiresTheRightTransactionAndExplicitIngestionIsAvailable() {
		OutboxTemplate template = new OutboxTemplate(store, null);
		assertThatThrownBy(() -> template.enqueue("topic", "", "", "{}")).isInstanceOf(IllegalStateException.class);
		var other = new DriverManagerDataSource("jdbc:h2:mem:other");
		new TransactionTemplate(new DataSourceTransactionManager(other)).executeWithoutResult(status ->
			assertThatThrownBy(() -> template.enqueue("topic", "", "", "{}")).isInstanceOf(IllegalStateException.class));
		tx.executeWithoutResult(status -> {
			template.enqueue("topic", "", "", "{}");
			status.setRollbackOnly();
		});
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isZero();
		OutboxEvent event = template.enqueueWithoutTransaction("topic", "", "", "{}");
		assertThat(status(event.id())).isEqualTo("PENDING");
	}

	@Test
	void activeSpringTransactionMustEnlistThisStoresJdbcConnection() throws Exception {
		var processed = new JdbcProcessedEventStore(jdbc);
		jdbc.execute(processed.createTableDdl());
		var guard = new IdempotentConsumerGuard(processed);
		var template = new OutboxTemplate(store, null);
		Runnable rejected = () -> {
			assertThatThrownBy(() -> template.enqueue("t", "", "", "v1")).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> guard.runOnce("g", "a", () -> {})).isInstanceOf(IllegalStateException.class);
		};
		var other = new DriverManagerDataSource("jdbc:h2:mem:other");
		new TransactionTemplate(new DataSourceTransactionManager(other)).executeWithoutResult(status -> rejected.run());
		TransactionSynchronizationManager.setActualTransactionActive(true);
		try (var connection = source.getConnection()) {
			var custom = new IdempotentConsumerGuard((g, id, at) -> true);
			assertThatThrownBy(() -> custom.runOnce("g", "a", () -> {})).isInstanceOf(IllegalStateException.class);
			TransactionSynchronizationManager.initSynchronization();
			rejected.run();
			connection.setAutoCommit(false);
			var holder = new ConnectionHolder(connection);
			holder.setSynchronizedWithTransaction(true);
			TransactionSynchronizationManager.bindResource(source, holder);
			try {
				rejected.run();
			} finally {
				TransactionSynchronizationManager.unbindResource(source);
			}
		} finally {
			TransactionSynchronizationManager.clear();
		}
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isZero();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void beforeCompletionRejectsFirstAccessAndEarlierRegisteredCallbacks(boolean enqueueEarlier) {
		var processed = new JdbcProcessedEventStore(jdbc);
		jdbc.execute(processed.createTableDdl());
		var guard = new IdempotentConsumerGuard(processed);
		var template = new OutboxTemplate(store, null);
		List<String> rejected = new ArrayList<>();
		tx.executeWithoutResult(status -> {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public int getOrder() {
					return HIGHEST_PRECEDENCE;
				}

				@Override
				public void beforeCompletion() {
					assertThatThrownBy(() -> template.enqueue("t", "", "", "v1"))
						.isInstanceOf(IllegalStateException.class);
					rejected.add("enqueue");
					assertThatThrownBy(() -> guard.runOnce("g", "a", () -> {}))
						.isInstanceOf(IllegalStateException.class);
					rejected.add("guard");
				}
			});
			if (enqueueEarlier) {
				template.enqueue("t", "", "", "v1");
			}
		});
		// Spring 会记录并吞掉 beforeCompletion 内的异常，必须在回调外核对其执行结果。
		assertThat(rejected).containsExactly("enqueue", "guard");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class))
			.isEqualTo(enqueueEarlier ? 1 : 0);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isZero();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void completionRejectsWritesEvenOnFirstUseButAllowsRequiresNew(boolean useBeforeCompletion) {
		var processed = new JdbcProcessedEventStore(jdbc);
		jdbc.execute(processed.createTableDdl());
		var guard = new IdempotentConsumerGuard(processed);
		var custom = new IdempotentConsumerGuard((g, id, at) -> true);
		var template = new OutboxTemplate(store, null);
		var inner = new TransactionTemplate(tx.getTransactionManager());
		inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		List<String> phases = new ArrayList<>();
		Runnable reject = () -> {
			assertThatThrownBy(() -> template.enqueue("t", "", "", "v1")).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> guard.runOnce("g", "x", () -> {})).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> custom.runOnce("g", "x", () -> {})).isInstanceOf(IllegalStateException.class);
		};
		tx.executeWithoutResult(status -> {
			if (useBeforeCompletion) {
				template.enqueue("t", "", "", "v1");
				assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
			}
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					reject.run();
					inner.executeWithoutResult(nested -> {
						template.enqueue("t", "", "", "v1");
						assertThat(guard.runOnce("g", "b", () -> {})).isTrue();
					});
					reject.run();
					phases.add("committed");
				}

				@Override
				public void afterCompletion(int result) {
					reject.run();
					phases.add("completed");
				}
			});
		});
		assertThat(phases).containsExactly("committed", "completed");
		int expected = useBeforeCompletion ? 2 : 1;
		tx.executeWithoutResult(status -> {
			template.enqueue("t", "", "", "v1");
			assertThat(guard.runOnce("g", "c", () -> {})).isTrue();
			status.setRollbackOnly();
		});
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isEqualTo(expected);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isEqualTo(expected);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void competingRecoveryCannotSpendUntouchedTailLease(boolean legacy) throws Exception {
		if (legacy) {
			jdbc.execute("ALTER TABLE sys_tx_outbox DROP COLUMN claim_token");
			jdbc.execute("ALTER TABLE sys_tx_outbox DROP COLUMN lease_recovery_count");
		}
		insert("head");
		insert("tail");
		var started = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var first = new OutboxRelay(store, event -> {
			assertThat(event.id()).isEqualTo("head");
			started.countDown();
			try {
				assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new AssertionError(ex);
			}
		}, "w1", 2, 0, 1, 50, 1000, 1000, clock);
		List<String> published = new ArrayList<>();
		var second = new OutboxRelay(new JdbcOutboxStore(jdbc), e -> published.add(e.id()),
			"w2", 1, 0, 1, 50, 1000, 1000, clock);
		try (var executor = Executors.newSingleThreadExecutor()) {
			var stalled = executor.submit(first::pollOnce);
			try {
				assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
				assertThat(status("head")).isEqualTo("PROCESSING");
				assertThat(status("tail")).isEqualTo("PENDING");
				clock.advanceMillis(1001);
				assertThat(second.pollOnce()).isOne();
				assertThat(published).containsExactly("tail");
				assertThat(status("tail")).isEqualTo("SENT");
				if (!legacy) {
					assertThat(status("head")).isEqualTo("DEAD");
					assertThat(jdbc.queryForObject("SELECT lease_recovery_count FROM sys_tx_outbox WHERE id = 'tail'",
						Integer.class)).isZero();
				}
			} finally {
				finish.countDown();
			}
			assertThat(stalled.get(5, TimeUnit.SECONDS)).isZero();
		}
	}

	@Test
	void databaseClockStampsImmediateEventsAndPreservesExplicitDelay() {
		jdbc.execute("ALTER TABLE sys_tx_outbox ADD updated_at TIMESTAMP(6)");
		var store = new JdbcOutboxStore(jdbc);
		Instant before = store.databaseNow();
		Instant ahead = before.plusSeconds(300);
		OutboxEvent delayed = tx.execute(status -> {
			store.insert(new OutboxEvent("a", "t", "", "", "", "", "v1", Map.of(),
				OutboxStatus.PENDING, 0, ahead, ahead, ""));
			return new OutboxTemplate(store, null).enqueue("t", "", "", "", "v1", Map.of(), ahead.plusSeconds(60));
		});
		var now = store.databaseNow();
		var times = jdbc.queryForMap("SELECT created_at, updated_at, next_retry_at FROM sys_tx_outbox WHERE id = 'a'");
		Instant created = ((Timestamp) times.get("created_at")).toInstant();
		assertThat(created).isBetween(before, now);
		assertThat(times.get("updated_at")).isEqualTo(times.get("created_at"));
		assertThat(times.get("next_retry_at")).isEqualTo(times.get("created_at"));
		List<String> published = new ArrayList<>();
		assertThat(new OutboxRelay(store, e -> published.add(e.id()), 2, 0, 50, 1000, 1000).pollOnce()).isOne();
		assertThat(published).containsExactly("a");
		assertThat(store.claimBatch("w", 1, ahead.plusSeconds(59))).isEmpty();
		assertThat(store.claimBatch("w", 1, ahead.plusSeconds(60))).extracting(OutboxEvent::id).containsExactly(delayed.id());
	}

	@Test
	void ddlRetainsMicrosecondPrecision() {
		for (JdbcDialect dialect : List.of(JdbcDialect.MYSQL, JdbcDialect.MYSQL_8)) {
			assertThat(dialect.currentTimestampExpression()).isEqualTo("CURRENT_TIMESTAMP(6)");
			assertThat(dialect.clockQuery()).isEqualTo("SELECT CURRENT_TIMESTAMP(6)");
		}
		for (String column : List.of("next_retry_at", "locked_at", "created_at", "sent_at")) {
			assertThat(store.createTableDdl()).contains(column + " TIMESTAMP(6)");
		}
		assertThat(new JdbcProcessedEventStore(jdbc).createTableDdl()).contains("processed_at TIMESTAMP(6)");
	}

	@Test
	void genericDuplicateRollsBackToSavepointWithoutLosingBeforeAndAfterWork() {
		var processed = new JdbcProcessedEventStore(jdbc);
		jdbc.execute(processed.createTableDdl());
		tx.executeWithoutResult(status -> {
			assertThat(processed.tryMarkProcessed("g", "a", START)).isTrue();
			assertThat(processed.tryMarkProcessed("g", "a", START)).isFalse();
			assertThat(processed.tryMarkProcessed("g", "b", START)).isTrue();
		});
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isEqualTo(2);
	}

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void ackRetriesNeverPublishAgainOrChargeTheDeliveryBudget(int failures) {
		insert("a");
		AtomicInteger attempts = new AtomicInteger();
		AtomicInteger publications = new AtomicInteger();
		var flaky = new JdbcOutboxStore(jdbc) {
			@Override
			public boolean tryMarkSent(String id, String worker, String token, Instant at) {
				if (attempts.incrementAndGet() <= failures) {
					throw new IllegalStateException("transient");
				}
				return super.tryMarkSent(id, worker, token, at);
			}
		};
		var relay = new OutboxRelay(flaky, e -> publications.incrementAndGet(), "w", 1, 0, 50, 1000, 1000, clock);
		assertThat(relay.pollOnce()).isEqualTo(failures == 2 ? 1 : 0);
		assertThat(publications).hasValue(1);
		assertThat(attempts).hasValue(3);
		assertThat(relay.ackFailureCount()).isEqualTo(failures == 2 ? 0 : 1);
		assertThat(status("a")).isEqualTo(failures == 2 ? "SENT" : "PROCESSING");
		assertThat(jdbc.queryForObject("SELECT retry_count FROM sys_tx_outbox", Integer.class)).isZero();
	}

	@Test
	void defaultRelayUsesDatabaseTimeAndBothBatchLimitsAreBounded() {
		var properties = new OutboxProperties();
		properties.setBatchSize(Integer.MAX_VALUE);
		assertThat(properties.getBatchSize()).isEqualTo(1000);
		assertThat(properties.getMaxLeaseRecoveries()).isEqualTo(5);
		AtomicInteger samples = new AtomicInteger();
		var timed = new JdbcOutboxStore(jdbc) {
			@Override
			Instant databaseNow() {
				samples.incrementAndGet();
				return super.databaseNow();
			}
		};
		insert("a");
		assertThat(new OutboxRelay(timed, e -> {}, 10, 0, 50, 1000, 1000).pollOnce()).isOne();
		assertThat(samples.get()).isGreaterThanOrEqualTo(3);
		jdbc.update("INSERT INTO sys_tx_outbox (id, topic, status, next_retry_at, created_at)"
			+ " SELECT CAST(X AS VARCHAR), 't', 'PENDING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP FROM SYSTEM_RANGE(1,1001)");
		tx.executeWithoutResult(status -> assertThat(store.claimBatch("w", Integer.MAX_VALUE,
			store.databaseNow().plusSeconds(1), "tok-a")).hasSize(1000));
	}
}
