package com.mugsun.core.tx.outbox;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tx.coordinator.LocalTxCoordinator;
import com.mugsun.core.tx.coordinator.SpringTransactionBridge;
import com.mugsun.core.tx.template.TxTemplate;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 基于 jqwik 的 Transactional Outbox 状态机属性测试与 TLC 反例回归测试。
 *
 * <p>配合 {@code src/test/resources/tla/OutboxStateMachine.tla} 形式化模型，在真实 H2（PostgreSQL 与 Oracle 兼容模式）
 * 上随机交错验证多节点并发认领、{@code kill -9} 僵尸锁回收、重试退避上限、乱序重复投递、消费端事务回滚、
 * Oracle 空串等价 NULL 语义与多租户隔离不变量。
 */
class OutboxStateMachinePropertyTest {

	private static final DriverManagerDataSource PG_DS = new DriverManagerDataSource(
		"jdbc:h2:mem:outbox_prop_pg_" + UUID.randomUUID().toString().replace("-", "")
			+ ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
		"sa", "");
	private static final JdbcTemplate PG_JDBC = new JdbcTemplate(PG_DS);
	private static final DataSourceTransactionManager PG_TX_MANAGER = new DataSourceTransactionManager(PG_DS);
	private static final TxTemplate PG_TX = new TxTemplate(
		new LocalTxCoordinator(new SpringTransactionBridge(PG_TX_MANAGER)), 30);
	private static final JdbcOutboxStore PG_OUTBOX = new JdbcOutboxStore(PG_JDBC, "sys_tx_outbox", false);
	private static final JdbcProcessedEventStore PG_PROCESSED = new JdbcProcessedEventStore(PG_JDBC);

	private static final DriverManagerDataSource ORACLE_DS = new DriverManagerDataSource(
		"jdbc:h2:mem:outbox_prop_ora_" + UUID.randomUUID().toString().replace("-", "")
			+ ";DB_CLOSE_DELAY=-1;MODE=Oracle",
		"sa", "");
	private static final JdbcTemplate ORACLE_JDBC = new JdbcTemplate(ORACLE_DS);
	private static final DataSourceTransactionManager ORACLE_TX_MANAGER = new DataSourceTransactionManager(ORACLE_DS);
	private static final TxTemplate ORACLE_TX = new TxTemplate(
		new LocalTxCoordinator(new SpringTransactionBridge(ORACLE_TX_MANAGER)), 30);
	private static final JdbcOutboxStore ORACLE_OUTBOX = new JdbcOutboxStore(ORACLE_JDBC, "sys_tx_outbox", false);

	static {
		PG_JDBC.execute(PG_OUTBOX.createTableDdl());
		PG_JDBC.execute(PG_PROCESSED.createTableDdl());
		ORACLE_JDBC.execute(ORACLE_OUTBOX.createTableDdl());
	}

	private static void resetPgTables() {
		PG_JDBC.update("DELETE FROM sys_tx_outbox");
		PG_JDBC.update("DELETE FROM sys_tx_processed_event");
	}

	private static void resetOracleTables() {
		ORACLE_JDBC.update("DELETE FROM sys_tx_outbox");
	}

	@Example
	void claimBatchRejectsStaleSnapshotDuringBackoffAndNeverRegressesRetryCount() throws Exception {
		resetPgTables();
		Instant t0 = Instant.parse("2026-12-26T00:00:00Z");
		OutboxEvent evt = new OutboxEvent(
			"evt-stale-cas", "order.created", "", "order", "o-1", "t-1", "{}",
			Map.of(), OutboxStatus.PENDING, 0, t0, t0, "");
		PG_OUTBOX.insert(evt);

		CountDownLatch w1Selected = new CountDownLatch(1);
		CountDownLatch w2Advanced = new CountDownLatch(1);

		// Intercept w1's SELECT inside claimBatch so w1 deterministically pauses right before its CAS UPDATE
		JdbcTemplate pausingJdbc = new JdbcTemplate(PG_DS) {
			@Override
			public <T> List<T> query(String sql, PreparedStatementSetter pss, RowMapper<T> rowMapper) {
				List<T> rows = super.query(sql, pss, rowMapper);
				w1Selected.countDown();
				try {
					assertThat(w2Advanced.await(5, TimeUnit.SECONDS)).isTrue();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new RuntimeException(e);
				}
				return rows;
			}
		};
		JdbcOutboxStore w1Store = new JdbcOutboxStore(pausingJdbc);

		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			Future<List<OutboxEvent>> w1Future = pool.submit(() -> w1Store.claimBatch("w1", 10, t0));
			assertThat(w1Selected.await(5, TimeUnit.SECONDS)).isTrue();

			// w2 claims and fails twice -> retry_count = 2, next_retry_at = t0 + 60s
			assertThat(PG_OUTBOX.claimBatch("w2", 10, t0)).hasSize(1);
			PG_OUTBOX.markRetry(evt.id(), "w2", 1, t0, "err-1");
			assertThat(PG_OUTBOX.claimBatch("w2", 10, t0)).hasSize(1);
			PG_OUTBOX.markRetry(evt.id(), "w2", 2, t0.plusSeconds(60), "err-2");
			w2Advanced.countDown();

			// w1 resumes its UPDATE with stale retry_count=0 and stale now=t0: CAS MUST reject!
			List<OutboxEvent> w1Claimed = w1Future.get(5, TimeUnit.SECONDS);
			assertThat(w1Claimed).isEmpty();
			assertThat(PG_JDBC.queryForObject(
				"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
				.isEqualTo(OutboxStatus.PENDING.name());
			assertThat(PG_JDBC.queryForObject(
				"SELECT retry_count FROM sys_tx_outbox WHERE id = ?", Integer.class, evt.id()))
				.isEqualTo(2);
		} finally {
			pool.shutdownNow();
		}
	}

	@Example
	void zombieProcessingEventuallyReachesDeadUnderRepeatedWorkerCrashes() {
		resetPgTables();
		MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
		int maxRecoveries = 3;
		long lockTimeoutMs = 60_000L;

		OutboxEvent poison = new OutboxEvent(
			"evt-poison", "order.poison", "", "order", "o-p", "t-1", "{}",
			Map.of(), OutboxStatus.PENDING, 0, clock.instant(), clock.instant(), "");
		PG_OUTBOX.insert(poison);

		// Worker crashes consume only the lease budget, even with zero delivery retries.
		for (int attempt = 0; attempt < maxRecoveries; attempt++) {
			List<OutboxEvent> claimed = PG_OUTBOX.claimBatch("crasher-" + attempt, 10, clock.instant());
			assertThat(claimed).hasSize(1);
			assertThat(claimed.get(0).retryCount()).isZero();
			// Worker dies without calling markSent/markRetry/markDead -> clock advances past lockTimeoutMs
			clock.advanceMillis(lockTimeoutMs + 1_000L);
			if (attempt + 1 < maxRecoveries) {
				PG_OUTBOX.resetStaleProcessing(clock.instant().minusMillis(lockTimeoutMs), clock.instant(), 0, maxRecoveries);
			}
		}

		// The final stale lease reaches the configured recovery limit.
		AtomicInteger poisonInvocations = new AtomicInteger();
		OutboxRelay healthyRelay = new OutboxRelay(PG_OUTBOX, e -> {
			poisonInvocations.incrementAndGet();
		}, "healthy-worker", 10, 0, maxRecoveries, 1000, 5000, lockTimeoutMs, clock);
		assertThat(healthyRelay.pollOnce()).isZero();
		assertThat(poisonInvocations.get()).isZero();

		assertThat(PG_JDBC.queryForObject(
			"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, poison.id()))
			.isEqualTo(OutboxStatus.DEAD.name());
		assertThat(PG_JDBC.queryForObject(
			"SELECT retry_count FROM sys_tx_outbox WHERE id = ?", Integer.class, poison.id()))
			.isZero();
		assertThat(PG_JDBC.queryForObject(
			"SELECT lease_recovery_count FROM sys_tx_outbox WHERE id = ?", Integer.class, poison.id()))
			.isEqualTo(maxRecoveries);
		assertThat(PG_OUTBOX.claimBatch("healthy-worker", 10, clock.instant())).isEmpty();
	}

	@Example
	void oracleModeEnqueueWithEmptyOptionalColumnsSucceedsEndToEnd() throws Throwable {
		resetOracleTables();
		TenantContextHolder.clear();
		OutboxTemplate template = new OutboxTemplate(ORACLE_OUTBOX, null);

		OutboxEvent created = ORACLE_TX.execute("oracle-empty-cols",
			() -> template.enqueue("order.created", "order", "o-ora-empty", "{\"ok\":true}"));

		List<OutboxEvent> claimed = ORACLE_OUTBOX.claimBatch("w-ora", 10, Instant.now().plusSeconds(1));
		assertThat(claimed).hasSize(1);
		OutboxEvent evt = claimed.get(0);
		assertThat(evt.id()).isEqualTo(created.id());
		assertThat(evt.tag()).isEmpty();
		assertThat(evt.tenantId()).isEmpty();
		assertThat(evt.headers()).isEmpty();
		assertThat(evt.lastError()).isEmpty();

		ORACLE_OUTBOX.markSent(evt.id(), "w-ora", Instant.now().plusSeconds(2));
		assertThat(ORACLE_JDBC.queryForObject(
			"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.isEqualTo(OutboxStatus.SENT.name());
	}

	@Example
	void headersWithEqualsBackslashAndNewlineRoundTripLosslessly() {
		resetPgTables();
		Instant now = Instant.parse("2026-12-26T00:00:00Z");
		Map<String, String> tricky = new LinkedHashMap<>();
		tricky.put("a=b", "c=d");
		tricky.put("k\\", "v\\=1\nline2");
		tricky.put("x=y=z", "");
		tricky.put("plain", "value");

		OutboxEvent evt = new OutboxEvent(
			"evt-headers", "order.created", "", "order", "o-h", "t-1", "{}",
			tricky, OutboxStatus.PENDING, 0, now, now, "");
		PG_OUTBOX.insert(evt);

		List<OutboxEvent> claimed = PG_OUTBOX.claimBatch("w-h", 10, now);
		assertThat(claimed).hasSize(1);
		assertThat(claimed.get(0).headers()).containsExactlyInAnyOrderEntriesOf(tricky);
	}

	@Example
	void guardRejectsBlankArgumentsAndRelayBackoffNeverOverflowsAndSupportsSyncRejected() {
		resetPgTables();
		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(PG_PROCESSED);
		assertThatThrownBy(() -> PG_TX.execute("blank-group", () -> guard.runOnce("  ", "evt-1", () -> {
		}))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> PG_TX.execute("blank-event", () -> guard.runOnce("grp-1", "", () -> {
		}))).isInstanceOf(IllegalArgumentException.class);

		// Huge baseBackoffMs must cap cleanly at 300_000ms without signed long overflow
		MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
		OutboxEvent evt = new OutboxEvent(
			"evt-backoff-ovf", "t.ovf", "", "agg", "1", "t-1", "{}",
			Map.of(), OutboxStatus.PENDING, 0, clock.instant(), clock.instant(), "");
		PG_OUTBOX.insert(evt);
		OutboxRelay relay = new OutboxRelay(PG_OUTBOX, e -> {
			throw new RuntimeException("boom");
		}, "w-ovf", 10, 5, Long.MAX_VALUE / 2, 1000, 60_000, clock);
		relay.pollOnce();
		Timestamp nextRetry = PG_JDBC.queryForObject(
			"SELECT next_retry_at FROM sys_tx_outbox WHERE id = ?", Timestamp.class, evt.id());
		assertThat(nextRetry.toInstant()).isEqualTo(clock.instant().plusMillis(300_000L));

		// Transaction synchronization active WITHOUT an actual DB transaction (e.g. Propagation.SUPPORTS)
		OutboxTemplate withRelay = new OutboxTemplate(PG_OUTBOX, relay);
		TransactionSynchronizationManager.initSynchronization();
		try {
			assertThatThrownBy(() -> withRelay.enqueue("t.sync", "agg", "1", "{}"))
				.isInstanceOf(IllegalStateException.class);
		} finally {
			TransactionSynchronizationManager.clearSynchronization();
		}
	}

	enum ActionType {
		CLAIM,
		PUBLISH_OK_MARK_SENT,
		PUBLISH_OK_THEN_PAUSE,
		PUBLISH_FAIL_MARK,
		PUBLISH_FAIL_THEN_PAUSE,
		CRASH_MID_PROCESSING,
		ADVANCE_CLOCK_RECOVER,
		STALE_LATE_MARK_SENT,
		STALE_LATE_MARK_RETRY,
		CONSUME_COMMIT,
		CONSUME_ROLLBACK
	}

	record SimAction(ActionType type, int workerIdx, int eventIdx, int groupIdx, long clockStepMs) {
	}

	record HeldClaim(OutboxEvent event, boolean published) {
	}

	@Property(tries = 500)
	void randomizedOutboxStateMachinePreservesSafetyAndLiveness(
		@ForAll("actionSequences") List<SimAction> actions,
		@ForAll @IntRange(min = 1, max = 3) int maxRetries
	) throws Throwable {
		resetPgTables();
		MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
		long lockTimeoutMs = 30_000L;
		long baseBackoffMs = 1_000L;

		List<String> eventIds = List.of("e1", "e2");
		String[] workers = {"w1", "w2"};
		String[] groups = {"billing", "audit"};

		for (String eid : eventIds) {
			PG_OUTBOX.insert(new OutboxEvent(
				eid, "order.event", "v1", "order", eid, "tenant-" + eid, "{\"id\":\"" + eid + "\"}",
				Map.of("eid", eid), OutboxStatus.PENDING, 0, clock.instant(), clock.instant(), ""));
		}

		// Model-side ghost state for verifying invariants after every step
		Map<String, Integer> maxRetrySeen = new HashMap<>();
		Map<String, Integer> maxRecoverySeen = new HashMap<>();
		Set<String> everPublished = new HashSet<>();
		Map<String, HeldClaim> workerHeld = new HashMap<>();
		Map<String, OutboxEvent> pausedPublished = new HashMap<>();
		Map<String, OutboxEvent> pausedFailed = new HashMap<>();
		Map<String, AtomicInteger> sideEffects = new HashMap<>();
		Map<String, Boolean> expectedCommitted = new HashMap<>();
		for (String eid : eventIds) {
			maxRetrySeen.put(eid, 0);
			for (String g : groups) {
				String key = g + ":" + eid;
				sideEffects.put(key, new AtomicInteger(0));
				expectedCommitted.put(key, false);
			}
		}

		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(PG_PROCESSED, clock);

		for (SimAction a : actions) {
			String w = workers[a.workerIdx()];
			String eid = eventIds.get(a.eventIdx());
			String group = groups[a.groupIdx()];

			switch (a.type()) {
				case CLAIM -> {
					if (!workerHeld.containsKey(w) && !pausedPublished.containsKey(w) && !pausedFailed.containsKey(w)) {
						Instant now = clock.instant();
						Map<String, Instant> nextRetryBefore = readNextRetryMap();
						List<OutboxEvent> claimed = PG_OUTBOX.claimBatch(w, 1, now);
						for (OutboxEvent ev : claimed) {
							// Safety: backoff MUST be respected
							assertThat(nextRetryBefore.get(ev.id())).isBeforeOrEqualTo(now);
							workerHeld.put(w, new HeldClaim(ev, false));
						}
					}
				}
				case PUBLISH_OK_MARK_SENT -> {
					HeldClaim held = workerHeld.remove(w);
					if (held != null) {
						if (held.event().retryCount() > maxRetries) {
							PG_OUTBOX.markDead(held.event().id(), w, held.event().retryCount(), "exhausted");
						} else {
							everPublished.add(held.event().id());
							PG_OUTBOX.markSent(held.event().id(), w, clock.instant());
						}
					}
				}
				case PUBLISH_OK_THEN_PAUSE -> {
					HeldClaim held = workerHeld.remove(w);
					if (held != null && held.event().retryCount() <= maxRetries) {
						// Message hits broker, then worker pauses BEFORE markSent (may expire & wake up later)
						everPublished.add(held.event().id());
						pausedPublished.put(w, held.event());
					}
				}
				case PUBLISH_FAIL_MARK -> {
					HeldClaim held = workerHeld.remove(w);
					if (held != null) {
						int nextR = held.event().retryCount() + 1;
						if (nextR > maxRetries) {
							PG_OUTBOX.markDead(held.event().id(), w, nextR, "pub-fail");
						} else {
							long backoff = baseBackoffMs * (1L << Math.min(nextR - 1, 10));
							PG_OUTBOX.markRetry(held.event().id(), w, nextR, clock.instant().plusMillis(backoff), "pub-fail");
						}
					}
				}
				case PUBLISH_FAIL_THEN_PAUSE -> {
					HeldClaim held = workerHeld.remove(w);
					if (held != null && held.event().retryCount() <= maxRetries) {
						// Publish fails, worker pauses BEFORE markRetry/markDead (may wake up after lease expiry)
						pausedFailed.put(w, held.event());
					}
				}
				case CRASH_MID_PROCESSING -> {
					// Worker dies (kill -9) mid-PROCESSING, abandoning DB lock until lease expiry
					workerHeld.remove(w);
					pausedPublished.remove(w);
					pausedFailed.remove(w);
				}
				case ADVANCE_CLOCK_RECOVER -> {
					clock.advanceMillis(a.clockStepMs());
					PG_OUTBOX.resetStaleProcessing(clock.instant().minusMillis(lockTimeoutMs), clock.instant(), maxRetries);
				}
				case STALE_LATE_MARK_SENT -> {
					OutboxEvent paused = pausedPublished.remove(w);
					if (paused != null) {
						PG_OUTBOX.markSent(paused.id(), w, clock.instant());
					}
				}
				case STALE_LATE_MARK_RETRY -> {
					OutboxEvent paused = pausedFailed.remove(w);
					if (paused != null) {
						int nextR = paused.retryCount() + 1;
						if (nextR > maxRetries) {
							PG_OUTBOX.markDead(paused.id(), w, nextR, "stale-late-dead");
						} else {
							PG_OUTBOX.markRetry(paused.id(), w, nextR,
								clock.instant().plusSeconds(10), "stale-late-err");
						}
					}
				}
				case CONSUME_COMMIT -> {
					if (everPublished.contains(eid)) {
						String key = group + ":" + eid;
						boolean ran = PG_TX.execute("consume-ok",
							() -> guard.runOnce(group, eid, () -> sideEffects.get(key).incrementAndGet()));
						if (expectedCommitted.get(key)) {
							assertThat(ran).isFalse();
						} else {
							assertThat(ran).isTrue();
							expectedCommitted.put(key, true);
						}
					}
				}
				case CONSUME_ROLLBACK -> {
					if (everPublished.contains(eid)) {
						String key = group + ":" + eid;
						int before = sideEffects.get(key).get();
						try {
							PG_TX.execute("consume-fail", () -> {
								boolean first = guard.runOnce(group, eid, () -> {
									throw new IllegalStateException("consumer-boom");
								});
								return first;
							});
						} catch (IllegalStateException ignored) {
							// Expected rollback of both dedup marker and business action
						}
						assertThat(sideEffects.get(key).get()).isEqualTo(before);
					}
				}
			}

			assertAllInvariants(eventIds, groups, maxRetries, maxRetrySeen, maxRecoverySeen,
				everPublished, sideEffects, expectedCommitted);
		}

		// Liveness drain: advance clock past lockTimeout + max backoff and relay to completion
		OutboxRelay drainRelay = new OutboxRelay(
			PG_OUTBOX, ev -> everPublished.add(ev.id()), "drain-worker",
			10, maxRetries, baseBackoffMs, 1000, lockTimeoutMs, clock);
		for (int round = 0; round < maxRetries + 4; round++) {
			clock.advanceMillis(lockTimeoutMs + 310_000L);
			drainRelay.pollOnce();
			assertAllInvariants(eventIds, groups, maxRetries, maxRetrySeen, maxRecoverySeen,
				everPublished, sideEffects, expectedCommitted);
		}

		// Liveness: EVERY committed event MUST reach terminal SENT or DEAD
		for (String eid : eventIds) {
			String st = PG_JDBC.queryForObject(
				"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, eid);
			assertThat(st).isIn(OutboxStatus.SENT.name(), OutboxStatus.DEAD.name());
		}

		// Duplicate redelivery check: delivering every published event twice to every group yields EXACTLY 1 side-effect
		for (String eid : everPublished) {
			for (String group : groups) {
				String key = group + ":" + eid;
				for (int dup = 0; dup < 2; dup++) {
					PG_TX.execute("final-consume", () ->
						guard.runOnce(group, eid, () -> sideEffects.get(key).incrementAndGet()));
				}
				assertThat(sideEffects.get(key).get()).isEqualTo(1);
			}
		}
	}

	private void assertAllInvariants(
		List<String> eventIds,
		String[] groups,
		int maxRetries,
		Map<String, Integer> maxRetrySeen,
		Map<String, Integer> maxRecoverySeen,
		Set<String> everPublished,
		Map<String, AtomicInteger> sideEffects,
		Map<String, Boolean> expectedCommitted
	) {
		for (String eid : eventIds) {
			Map<String, Object> row = PG_JDBC.queryForMap(
				"SELECT status, retry_count, lease_recovery_count, locked_by, locked_at, claim_token, last_error"
					+ " FROM sys_tx_outbox WHERE id = ?", eid);
			String status = (String) row.get("status");
			int retry = ((Number) row.get("retry_count")).intValue();
			Object lockedBy = row.get("locked_by");
			Object lockedAt = row.get("locked_at");

			assertThat(status).isIn("PENDING", "PROCESSING", "SENT", "DEAD");
			assertThat(retry).isGreaterThanOrEqualTo(maxRetrySeen.get(eid));
			assertThat(retry).isLessThanOrEqualTo(maxRetries + 1);
			maxRetrySeen.put(eid, retry);
			int recoveries = ((Number) row.get("lease_recovery_count")).intValue();
			int recoveryLimit = OutboxProperties.DEFAULT_MAX_LEASE_RECOVERIES;
			assertThat(recoveries).isBetween(maxRecoverySeen.getOrDefault(eid, 0), recoveryLimit);
			maxRecoverySeen.put(eid, recoveries);

			if ("PROCESSING".equals(status)) {
				assertThat(lockedBy).isNotNull();
				assertThat(lockedAt).isNotNull();
			} else {
				assertThat(lockedBy).isNull();
				assertThat(lockedAt).isNull();
				assertThat(row.get("claim_token")).isNull();
			}
			if ("SENT".equals(status)) {
				assertThat(everPublished).contains(eid);
			}
			if ("DEAD".equals(status)) {
				boolean deliveryExhausted = retry == maxRetries + 1;
				boolean leaseExhausted = recoveries == recoveryLimit;
				assertThat(deliveryExhausted ^ leaseExhausted).as("single DEAD reason for %s", eid).isTrue();
				if (leaseExhausted) {
					assertThat(row.get("last_error")).isEqualTo("lease recoveries exhausted");
				} else {
					assertThat(row.get("last_error")).isIn("pub-fail", "stale-late-dead", "exhausted");
				}
			} else {
				assertThat(retry).isLessThanOrEqualTo(maxRetries);
				assertThat(recoveries).isLessThan(recoveryLimit);
			}
		}
		for (String eid : eventIds) {
			for (String g : groups) {
				String key = g + ":" + eid;
				int count = sideEffects.get(key).get();
				assertThat(count).isLessThanOrEqualTo(1);
				assertThat(count == 1).isEqualTo(expectedCommitted.get(key));
			}
		}
	}

	private Map<String, Instant> readNextRetryMap() {
		Map<String, Instant> result = new HashMap<>();
		PG_JDBC.query("SELECT id, next_retry_at FROM sys_tx_outbox", rs -> {
			result.put(rs.getString("id"), rs.getTimestamp("next_retry_at").toInstant());
		});
		return result;
	}

	@Property(tries = 500)
	void oracleModeNullAndSpecialHeadersRoundTrip(
		@ForAll("optionalText") String tag,
		@ForAll("optionalText") String aggregateType,
		@ForAll("optionalText") String aggregateId,
		@ForAll("optionalText") String tenantId,
		@ForAll("optionalText") String payload,
		@ForAll("specialHeaders") Map<String, String> headers,
		@ForAll("errorText") String errorMsg
	) {
		resetOracleTables();
		Instant now = Instant.parse("2026-12-26T00:00:00Z");
		String id = "ora-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

		OutboxEvent input = new OutboxEvent(
			id, "oracle.topic", tag, aggregateType, aggregateId, tenantId,
			payload, headers, OutboxStatus.PENDING, 0, now, now, "");
		ORACLE_OUTBOX.insert(input);

		List<OutboxEvent> claimed = ORACLE_OUTBOX.claimBatch("w-ora", 10, now);
		assertThat(claimed).hasSize(1);
		OutboxEvent got = claimed.get(0);
		assertThat(got.tag()).isEqualTo(tag);
		assertThat(got.aggregateType()).isEqualTo(aggregateType);
		assertThat(got.aggregateId()).isEqualTo(aggregateId);
		assertThat(got.tenantId()).isEqualTo(tenantId);
		assertThat(got.payload()).isEqualTo(payload);
		assertThat(got.headers()).containsExactlyInAnyOrderEntriesOf(headers);
		assertThat(got.lastError()).isNotNull().isEmpty();

		ORACLE_OUTBOX.markRetry(id, "w-ora", 1, now, errorMsg);
		List<OutboxEvent> retried = ORACLE_OUTBOX.claimBatch("w-ora", 10, now);
		assertThat(retried).hasSize(1);
		String expectedErr = errorMsg.length() <= 1000 ? errorMsg : errorMsg.substring(0, 1000);
		assertThat(retried.get(0).lastError()).isEqualTo(expectedErr);

		ORACLE_OUTBOX.markSent(id, "w-ora", now.plusSeconds(1));
		assertThat(ORACLE_JDBC.queryForObject(
			"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, id))
			.isEqualTo(OutboxStatus.SENT.name());
	}

	record TenantEventSpec(String tenantId, String payload) {
	}

	@Property(tries = 500)
	void multiTenantIsolationAcrossRelayAndConsumers(
		@ForAll("tenantBatches") List<TenantEventSpec> batch
	) throws Throwable {
		resetPgTables();
		OutboxTemplate template = new OutboxTemplate(PG_OUTBOX, null);
		Map<String, String> expectedTenantByEventId = new LinkedHashMap<>();
		Map<String, String> expectedPayloadByEventId = new LinkedHashMap<>();

		for (int i = 0; i < batch.size(); i++) {
			TenantEventSpec spec = batch.get(i);
			String aggId = "agg-" + i;
			OutboxEvent created = TenantContextHolder.execute(
				spec.tenantId().isEmpty() ? null : spec.tenantId(),
				() -> {
					try {
						return PG_TX.execute("enqueue-" + aggId,
							() -> template.enqueue("tenant.events", "t", "order", aggId, spec.payload(), Map.of("seq", aggId)));
					} catch (Throwable t) {
						throw new RuntimeException(t);
					}
				});
			expectedTenantByEventId.put(created.id(), spec.tenantId());
			expectedPayloadByEventId.put(created.id(), spec.payload());
		}

		// Relay runs while thread-local TenantContextHolder holds an unrelated tenant ->
		// publisher MUST observe event.tenantId() (or empty for blank), NEVER the outer canary,
		// and outer context MUST be restored cleanly after pollOnce (even if an event fails).
		List<OutboxEvent> delivered = new CopyOnWriteArrayList<>();
		Map<String, String> observedTenantInPublisher = new HashMap<>();
		OutboxRelay relay = new OutboxRelay(PG_OUTBOX, ev -> {
			observedTenantInPublisher.put(ev.id(), TenantContextHolder.currentTenantId().orElse(""));
			delivered.add(ev);
		}, "relay-mt", 50, 2, 100, 1000, 60_000, Clock.systemUTC());
		String afterRelayTenant = TenantContextHolder.execute("t-unrelated-leak-canary", () -> {
			relay.pollOnce();
			return TenantContextHolder.currentTenantId().orElse("");
		});
		assertThat(afterRelayTenant).isEqualTo("t-unrelated-leak-canary");

		assertThat(delivered).hasSize(batch.size());
		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(PG_PROCESSED);
		Map<String, AtomicInteger> groupACounts = new HashMap<>();
		Map<String, AtomicInteger> groupBCounts = new HashMap<>();

		for (OutboxEvent ev : delivered) {
			String expectedTenant = expectedTenantByEventId.get(ev.id());
			assertThat(ev.tenantId()).isEqualTo(expectedTenant);
			assertThat(observedTenantInPublisher.get(ev.id())).isEqualTo(expectedTenant);
			assertThat(ev.payload()).isEqualTo(expectedPayloadByEventId.get(ev.id()));
			assertThat(ev.tenantId()).isNotEqualTo("t-unrelated-leak-canary");

			groupACounts.put(ev.id(), new AtomicInteger());
			groupBCounts.put(ev.id(), new AtomicInteger());

			// Duplicate delivery to groupA and groupB -> strictly isolated & at-most-once each
			for (int dup = 0; dup < 2; dup++) {
				PG_TX.execute("ga", () -> guard.runOnce("group-a", ev.id(), () -> groupACounts.get(ev.id()).incrementAndGet()));
				PG_TX.execute("gb", () -> guard.runOnce("group-b", ev.id(), () -> groupBCounts.get(ev.id()).incrementAndGet()));
			}
			assertThat(groupACounts.get(ev.id()).get()).isEqualTo(1);
			assertThat(groupBCounts.get(ev.id()).get()).isEqualTo(1);
		}
	}

	@Provide
	Arbitrary<List<SimAction>> actionSequences() {
		Arbitrary<SimAction> single = Combinators.combine(
			Arbitraries.of(ActionType.class),
			Arbitraries.integers().between(0, 1),
			Arbitraries.integers().between(0, 1),
			Arbitraries.integers().between(0, 1),
			Arbitraries.of(500L, 1_500L, 10_000L, 35_000L)
		).as(SimAction::new);
		return single.list().ofMinSize(10).ofMaxSize(28);
	}

	@Provide
	Arbitrary<String> optionalText() {
		return Arbitraries.oneOf(
			Arbitraries.just(""),
			Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(20),
			Arbitraries.of("t-001", "中文负载", "{\"k\":\"v=1\"}")
		);
	}

	@Provide
	Arbitrary<String> errorText() {
		return Arbitraries.oneOf(
			Arbitraries.just(""),
			Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(40),
			Arbitraries.just("E".repeat(1200))
		);
	}

	@Provide
	Arbitrary<Map<String, String>> specialHeaders() {
		Arbitrary<String> key = Arbitraries.oneOf(
			Arbitraries.strings().withChars("abc=\\xyz12").ofMinLength(1).ofMaxLength(10),
			Arbitraries.of("trace=id", "k\\", "x=y=z", "tenant")
		);
		Arbitrary<String> val = Arbitraries.oneOf(
			Arbitraries.just(""),
			Arbitraries.strings().withChars("abc=\\\n123").ofMinLength(1).ofMaxLength(12)
		);
		return Arbitraries.maps(key, val).ofMinSize(0).ofMaxSize(5);
	}

	@Provide
	Arbitrary<List<TenantEventSpec>> tenantBatches() {
		Arbitrary<TenantEventSpec> item = Combinators.combine(
			Arbitraries.of("", "t-alpha", "t-beta", "t-gamma"),
			Arbitraries.strings().alpha().ofMinLength(0).ofMaxLength(16)
		).as(TenantEventSpec::new);
		return item.list().ofMinSize(1).ofMaxSize(8);
	}

	private static final class MutableClock extends Clock {
		private final AtomicReference<Instant> current;

		MutableClock(Instant initial) {
			this.current = new AtomicReference<>(initial);
		}

		void advanceMillis(long millis) {
			current.updateAndGet(t -> t.plusMillis(millis));
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}
	}
}
