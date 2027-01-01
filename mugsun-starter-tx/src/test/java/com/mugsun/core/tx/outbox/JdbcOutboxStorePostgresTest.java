package com.mugsun.core.tx.outbox;

import com.mybatisflex.core.datasource.FlexDataSource;
import com.mybatisflex.spring.FlexTransactionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
@Execution(ExecutionMode.SAME_THREAD)
@SuppressWarnings("deprecation")
class JdbcOutboxStorePostgresTest {

	@Container
	private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

	private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
	private JdbcTemplate jdbc;
	private TransactionTemplate transactions;
	private JdbcOutboxStore outbox;

	@BeforeEach
	void setup() {
		var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		jdbc = new JdbcTemplate(source);
		transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
		transactions.setTimeout(30);
		outbox = new JdbcOutboxStore(jdbc, "sys_tx_outbox", false);
		jdbc.execute("DROP TABLE IF EXISTS sys_tx_outbox, sys_tx_processed_event, tx_effects");
		jdbc.execute(outbox.createTableDdl());
		outbox.createIndexesDdl().forEach(jdbc::execute);
	}

	@Test
	void duplicateGuardLeavesBothTransactionsUsableAndCommitted() throws Exception {
		OutboxTransactionRace.verifyGuard(jdbc, transactions);
	}

	@Test
	void flexRollsBackPriorJdbcWriteOutboxAndDedupThenAllowsConcurrentRetry() throws Exception {
		var flex = new FlexDataSource("a", jdbc.getDataSource());
		var business = new JdbcTemplate(flex);
		var tx = new TransactionTemplate(new FlexTransactionManager());
		tx.setTimeout(30);
		var template = new OutboxTemplate(new JdbcOutboxStore(business), null);
		var processed = new JdbcProcessedEventStore(business);
		var guard = new IdempotentConsumerGuard(processed);
		jdbc.execute(processed.createTableDdl());
		jdbc.execute("CREATE TABLE tx_effects (id VARCHAR(16) PRIMARY KEY)");
		tx.executeWithoutResult(status -> {
			business.update("INSERT INTO tx_effects VALUES ('a')");
			template.enqueue("a", "a", "a", "v1");
			assertThat(guard.runOnce("g", "a", () -> {})).isTrue();
			assertThat(business.queryForObject("SELECT COUNT(*) FROM tx_effects", Integer.class)).isOne();
			assertThat(business.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isOne();
			assertThat(business.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isOne();
			status.setRollbackOnly();
		});
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tx_effects", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isZero();
		jdbc.execute("DROP TABLE tx_effects");
		OutboxTransactionRace.verifyGuard(business, tx);
	}

	@Test
	void skipLockedWorkersQuarantinePoisonAndDeliverDisjointClaims() throws Exception {
		outbox.insert(event("bad", T0.minusSeconds(1)));
		jdbc.update("UPDATE sys_tx_outbox SET topic = ' ', retry_count = -1 WHERE id = 'bad'");
		jdbc.update("INSERT INTO sys_tx_outbox (id, topic, status, next_retry_at, created_at)"
			+ " SELECT 'e' || n, 'topic', 'PENDING', ?, ? FROM generate_series(1, 100) AS n",
			Timestamp.from(T0), Timestamp.from(T0));
		var claimedTogether = new CyclicBarrier(2);
		var delivered = new ConcurrentLinkedQueue<String>();
		OutboxPublisher publisher = event -> delivered.add(event.id());
		var batches = OutboxTransactionRace.concurrently(transactions, worker -> {
			jdbc.execute("SET LOCAL lock_timeout = '8s'");
			String token = "tok-" + worker;
			List<OutboxEvent> events = outbox.claimBatch(worker, 51, T0.plusSeconds(1), token);
			// 保持两个事务的行锁直到双方都完成认领，串行等待或重复选中必然失败。
			OutboxTransactionRace.await(claimedTogether);
			for (OutboxEvent event : events) {
				publisher.publish(event);
				assertThat(outbox.tryMarkSent(event.id(), worker, token, T0.plusSeconds(2))).isTrue();
			}
			return events.stream().map(OutboxEvent::id).toList();
		});
		assertThat(batches).allSatisfy(ids -> assertThat(ids).hasSizeBetween(49, 51));
		assertThat(batches.getFirst()).doesNotContainAnyElementsOf(batches.getLast());
		assertThat(batches.stream().flatMap(List::stream).toList()).hasSize(100).doesNotHaveDuplicates();
		assertThat(delivered).hasSize(100).doesNotHaveDuplicates().doesNotContain("bad");
		assertThat(outbox.quarantinedCount()).isOne();
		assertThat(count("status = 'DEAD' AND id = 'bad' AND locked_by IS NULL AND locked_at IS NULL"
			+ " AND claim_token IS NULL AND last_error <> ''")).isOne();
		assertThat(count("status = 'SENT' AND sent_at IS NOT NULL AND retry_count = 0")).isEqualTo(100);
	}

	@Test
	void untouchedReleaseAndStaleRecoveryFenceOlderClaimsWithoutChargingRetries() {
		outbox.insert(event("a", T0));
		assertThat(outbox.claimBatch("w", 1, T0, "tok-a")).hasSize(1);
		assertThat(outbox.releaseClaim("a", "w", "tok-a", T0)).isTrue();
		assertThat(count("status = 'PENDING' AND retry_count = 0 AND lease_recovery_count = 0"
			+ " AND locked_by IS NULL AND locked_at IS NULL AND claim_token IS NULL")).isOne();
		assertThat(outbox.claimBatch("w", 1, T0, "tok-b")).hasSize(1);
		Instant now = T0.plusSeconds(30);
		assertThat(outbox.resetStaleProcessing(T0, now, 0, 2)).isOne();
		assertThat(count("status = 'PENDING' AND retry_count = 0 AND lease_recovery_count = 1")).isOne();
		assertThat(outbox.claimBatch("w", 1, now, "tok-c")).hasSize(1);
		assertThat(outbox.tryMarkSent("a", "w", "tok-b", now)).isFalse();
		assertThat(outbox.tryMarkRetry("a", "w", "tok-b", 1, now, "err")).isFalse();
		assertThat(outbox.tryMarkDead("a", "w", "tok-b", 1, "err")).isFalse();
		assertThat(outbox.releaseClaim("a", "w", "tok-a", now)).isFalse();
		assertThat(outbox.isClaimedBy("a", "w", "tok-c", T0)).isTrue();
		assertThat(outbox.tryMarkSent("a", "w", "tok-c", now)).isTrue();
		assertThat(count("status = 'SENT' AND retry_count = 0 AND lease_recovery_count = 1")).isOne();
	}

	private int count(String predicate) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox WHERE " + predicate, Integer.class);
	}

	private static OutboxEvent event(String id, Instant at) {
		return new OutboxEvent(id, "topic", "", "", "", "", "{}", Map.of(), OutboxStatus.PENDING, 0, at, at, "");
	}

}
