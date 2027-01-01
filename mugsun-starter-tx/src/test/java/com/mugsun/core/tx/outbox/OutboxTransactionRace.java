package com.mugsun.core.tx.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** 在两条独立连接上同时进入业务逻辑，断言在两个事务都提交后执行。 */
final class OutboxTransactionRace {

	private OutboxTransactionRace() {}

	static void verifyGuard(JdbcTemplate jdbc, TransactionTemplate transactions) throws Exception {
		var processed = new JdbcProcessedEventStore(jdbc);
		jdbc.execute(processed.createTableDdl());
		jdbc.execute("CREATE TABLE tx_effects (id VARCHAR(16) PRIMARY KEY)");
		var guard = new IdempotentConsumerGuard(processed);
		AtomicInteger actions = new AtomicInteger();
		var outcomes = concurrently(transactions, worker -> {
			boolean won = guard.runOnce("g", "a", () -> {
				actions.incrementAndGet();
				jdbc.update("INSERT INTO tx_effects VALUES ('business')");
			});
			// PostgreSQL 吞掉唯一键异常后若事务已中止，这条查询将报 25P02。
			assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isOne();
			jdbc.update("INSERT INTO tx_effects VALUES (?)", worker);
			return won;
		});
		assertThat(outcomes).containsExactlyInAnyOrder(true, false);
		assertThat(actions).hasValue(1);
		assertThat(jdbc.queryForList("SELECT id FROM tx_effects", String.class))
			.containsExactlyInAnyOrder("business", "w1", "w2");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_processed_event", Integer.class)).isOne();
	}

	static <T> List<T> concurrently(TransactionTemplate transactions, Function<String, T> operation) throws Exception {
		var start = new CyclicBarrier(2);
		Function<String, T> run = worker -> transactions.execute(status -> {
			await(start);
			return operation.apply(worker);
		});
		var pool = Executors.newFixedThreadPool(2);
		try {
			var first = pool.submit(() -> run.apply("w1"));
			var second = pool.submit(() -> run.apply("w2"));
			return List.of(first.get(35, TimeUnit.SECONDS), second.get(35, TimeUnit.SECONDS));
		} finally {
			pool.shutdownNow();
		}
	}

	static void await(CyclicBarrier barrier) {
		try {
			barrier.await(12, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}
}
