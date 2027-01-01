package com.mugsun.core.tx.outbox;

import com.mugsun.core.mq.template.MqTemplate;
import com.mugsun.core.mq.transport.LocalMqTransport;
import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.MDC;
import com.mugsun.core.tx.coordinator.LocalTxCoordinator;
import com.mugsun.core.tx.coordinator.SeataXidBridge;
import com.mugsun.core.tx.coordinator.SpringTransactionBridge;
import com.mugsun.core.tx.template.TxTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("真实 JDBC 事务与 Transactional Outbox 端到端测试")
class JdbcOutboxEndToEndTest {

	private JdbcTemplate jdbc;
	private DataSourceTransactionManager txManager;
	private TxTemplate txTemplate;
	private JdbcOutboxStore outboxStore;
	private JdbcProcessedEventStore processedStore;

	@BeforeEach
	void setUp() {
		String db = "outbox_" + UUID.randomUUID().toString().replace("-", "");
		DriverManagerDataSource ds = new DriverManagerDataSource(
			"jdbc:h2:mem:" + db + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
		this.jdbc = new JdbcTemplate(ds);
		this.txManager = new DataSourceTransactionManager(ds);
		this.txTemplate = new TxTemplate(new LocalTxCoordinator(new SpringTransactionBridge(txManager)), 30);
		this.outboxStore = new JdbcOutboxStore(jdbc);
		this.processedStore = new JdbcProcessedEventStore(jdbc);

		jdbc.execute("CREATE TABLE biz_order (id VARCHAR(64) PRIMARY KEY, amount INT NOT NULL)");
		jdbc.execute(outboxStore.createTableDdl());
		jdbc.execute(processedStore.createTableDdl());
	}

	@AfterEach
	void tearDown() {
		TenantContextHolder.clear();
		SeataXidBridge.restoreXid(null);
	}

	@Test
	@DisplayName("业务写库 + Outbox 入队在同一 JDBC 事务内：异常时同时回滚，零幽灵事件")
	void rollbackRollsBackBothBusinessAndOutbox() {
		OutboxTemplate outbox = new OutboxTemplate(outboxStore, null);

		assertThatThrownBy(() -> txTemplate.execute("create-order-fail", () -> {
			jdbc.update("INSERT INTO biz_order (id, amount) VALUES (?, ?)", "o-1", 100);
			outbox.enqueue("order.created", "order", "o-1", "{\"id\":\"o-1\"}");
			throw new IllegalStateException("downstream-check-failed");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_order", Integer.class)).isZero();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isZero();
	}

	@Test
	@DisplayName("提交后中继器成功投递，消费端幂等守卫保证重复投递仅执行一次")
	void commitRelayAndIdempotentConsumer() {
		OutboxTemplate outbox = new OutboxTemplate(outboxStore, null);
		List<OutboxEvent> published = new CopyOnWriteArrayList<>();
		OutboxRelay relay = new OutboxRelay(outboxStore, published::add, 10, 3, 100, 1000, 60_000);

		OutboxEvent created = TenantContextHolder.execute("t-001", () -> {
			try {
				return txTemplate.execute("create-order-ok", () -> {
					jdbc.update("INSERT INTO biz_order (id, amount) VALUES (?, ?)", "o-2", 250);
					return outbox.enqueue("order.created", "paid", "order", "o-2", "{\"amount\":250}", Map.of("source", "api"));
				});
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		});

		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_order", Integer.class)).isEqualTo(1);
		assertThat(relay.pollOnce()).isEqualTo(1);
		assertThat(published).hasSize(1);
		OutboxEvent sent = published.get(0);
		assertThat(sent.id()).isEqualTo(created.id());
		assertThat(sent.tenantId()).isEqualTo("t-001");
		assertThat(sent.headers()).containsEntry("source", "api");
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, created.id()))
			.isEqualTo(OutboxStatus.SENT.name());

		// 消费端幂等守卫：同一事件重复投递两次，业务只执行一次（每次都在业务事务内调用）
		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(processedStore);
		AtomicInteger handled = new AtomicInteger();
		assertThat(inTxGuard(guard, "billing-svc", sent.id(), handled::incrementAndGet)).isTrue();
		assertThat(inTxGuard(guard, "billing-svc", sent.id(), handled::incrementAndGet)).isFalse();
		assertThat(handled.get()).isEqualTo(1);

		// 无事务调用守卫直接拒绝：登记即提交、业务失败撤不回占位会把消息误吞
		assertThatThrownBy(() -> guard.runOnce("billing-svc", "evt-no-tx", () -> {
		})).isInstanceOf(IllegalStateException.class);
	}

	/** 业务失败时去重登记随事务回滚：下一次投递仍能执行；过了 CAS 的旧 worker 收尾不许覆盖新状态 */
	@Test
	@DisplayName("幂等登记随业务回滚；旧 worker 的标记写不进已被别人认领的事件")
	void guardRollbackAndStaleWorkerCas() {
		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(processedStore);
		assertThatThrownBy(() -> inTxGuard(guard, "billing-svc", "evt-fail-1", () -> {
			throw new IllegalStateException("business-down");
		})).isInstanceOf(IllegalStateException.class);
		AtomicInteger handled = new AtomicInteger();
		assertThat(inTxGuard(guard, "billing-svc", "evt-fail-1", handled::incrementAndGet)).isTrue();
		assertThat(handled.get()).isEqualTo(1);

		// CAS：w1 认领后锁超时，w2 重新认领并投递成功；w1 的失败收尾不许把 SENT 改回 PENDING
		OutboxEvent evt = new OutboxEvent(
			"evt-cas-1", "order.created", "", "order", "o-cas", "t-1", "{}",
			Map.of(), OutboxStatus.PENDING, 0, Instant.now(), Instant.now(), "");
		outboxStore.insert(evt);
		assertThat(outboxStore.claimBatch("w1", 10, Instant.now())).hasSize(1);
		outboxStore.resetStaleProcessing(Instant.now().plusSeconds(2), Instant.now());
		assertThat(outboxStore.claimBatch("w2", 10, Instant.now())).hasSize(1);
		outboxStore.markSent(evt.id(), "w2", Instant.now());
		outboxStore.markRetry(evt.id(), "w1", 9, Instant.now().plusSeconds(30), "stale-fail");
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.isEqualTo(OutboxStatus.SENT.name());
	}

	/** 配了中继器时不在事务里入队直接拒绝（先落库再触发投递，业务回滚收不回事件） */
	@Test
	@DisplayName("无事务入队（配了中继器时）被拒绝，且没有落行")
	void enqueueWithoutTransactionIsRejected() {
		OutboxRelay relay = new OutboxRelay(outboxStore, e -> {
		}, 10, 3, 100, 1000, 60_000);
		OutboxTemplate outbox = new OutboxTemplate(outboxStore, relay);
		assertThatThrownBy(() -> outbox.enqueue("order.created", "order", "o-no-tx", "{}"))
			.isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_tx_outbox", Integer.class)).isZero();
	}

	/** 在编程式事务里调守卫（守卫要求真实事务存在，行为异常原样透传） */
	private boolean inTxGuard(IdempotentConsumerGuard guard, String group, String eventId, Runnable action) {
		try {
			return txTemplate.execute("consume", () -> guard.runOnce(group, eventId, action));
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	@Test
	@DisplayName("本地 MQ 消费事务回滚后事件仍待重试，原事件 ID 再投成功后才进入 SENT")
	void localMqFailureRetriesWithSameEventIdAfterConsumerRollback() {
		MqTemplate mq = new MqTemplate(new LocalMqTransport(), "local:");
		OutboxPublisher publisher = MqOutboxPublisherFactory.from(mq);
		OutboxEvent event = OutboxEvent.pending("orders", "paid", "order", "o1", "", "{}", Map.of());
		outboxStore.insert(event);
		IdempotentConsumerGuard guard = new IdempotentConsumerGuard(processedStore);
		AtomicInteger attempts = new AtomicInteger();
		AtomicInteger successfulConsumer = new AtomicInteger();
		mq.subscribe("orders", message -> inTxGuard(guard, "billing", message.id(), () -> {
			assertThat(message.id()).isEqualTo(event.id());
			jdbc.update("INSERT INTO biz_order (id, amount) VALUES (?, ?)", "o1", 100);
			if (attempts.incrementAndGet() == 1) {
				throw new IllegalStateException("billing unavailable");
			}
		}));
		mq.subscribe("orders", message -> inTxGuard(guard, "audit", message.id(), successfulConsumer::incrementAndGet));

		Instant now = event.createdAt().plusSeconds(1);
		OutboxRelay first = new OutboxRelay(outboxStore, publisher, "w1", 1, 2, 100, 1000, 60_000,
			Clock.fixed(now, ZoneOffset.UTC));
		assertThat(first.pollOnce()).isZero();
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox", String.class)).isEqualTo("PENDING");
		assertThat(jdbc.queryForObject("SELECT retry_count FROM sys_tx_outbox", Integer.class)).isOne();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_order", Integer.class)).isZero();
		assertThat(successfulConsumer.get()).isOne();

		OutboxRelay retry = new OutboxRelay(outboxStore, publisher, "w2", 1, 2, 100, 1000, 60_000,
			Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC));
		assertThat(retry.pollOnce()).isOne();
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox", String.class)).isEqualTo("SENT");
		assertThat(jdbc.queryForObject("SELECT last_error FROM sys_tx_outbox", String.class)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_order", Integer.class)).isOne();
		assertThat(attempts.get()).isEqualTo(2);
		assertThat(successfulConsumer.get()).isOne();
	}

	@Test
	@DisplayName("Outbox 错误列保留根因类、错误码、traceId 与脱敏摘要（<=256B），同时脱敏口令与令牌")
	void structuredSanitizedLastErrorPreservesDiagnosticsAndMasksSecrets() {
		MqTemplate mq = new MqTemplate(new LocalMqTransport(), "");
		OutboxEvent event = OutboxEvent.pending("orders", "", "order", "o1", "", "{}", Map.of());
		outboxStore.insert(event);
		mq.subscribe("orders", message -> {
			throw new RuntimeException("outer", new ServiceException(
				"upstream fail password=s3cr3t! Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig "
					+ "accessToken=tok123 user@example.com 13800138000 " + "x".repeat(300)));
		});
		MDC.put("traceId", "tr-9988");
		try {
			OutboxRelay relay = new OutboxRelay(outboxStore, MqOutboxPublisherFactory.from(mq),
				"worker", 1, 0, 100, 1000, 60_000, Clock.fixed(event.createdAt().plusSeconds(1), ZoneOffset.UTC));
			assertThat(relay.pollOnce()).isZero();
		} finally {
			MDC.remove("traceId");
		}
		String lastError = jdbc.queryForObject("SELECT last_error FROM sys_tx_outbox WHERE id = ?",
			String.class, event.id());
		assertThat(lastError)
			.contains("ServiceException")
			.contains("code=400")
			.contains("trace=tr-9988")
			.contains("password=***")
			.contains("Bearer ***")
			.contains("accessToken=***")
			.contains("***@***")
			.doesNotContain("s3cr3t!")
			.doesNotContain("eyJhbGciOiJIUzI1NiJ9")
			.doesNotContain("tok123")
			.doesNotContain("user@example.com")
			.doesNotContain("13800138000");
		assertThat(lastError.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(256);
	}

	@Test
	@DisplayName("投递失败按指数退避重试，超过上限进入 DEAD 状态")
	void retryBackoffAndDeadTransition() {
		OutboxTemplate outbox = new OutboxTemplate(outboxStore, null);
		AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T00:00:00Z"));
		Clock mutableClock = new Clock() {
			@Override
			public ZoneOffset getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(java.time.ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				return now.get();
			}
		};

		OutboxEvent evt = new OutboxEvent(
			"evt-retry-1", "tenant.purged", "", "tenant", "t-9", "t-9", "{}",
			Map.of(), OutboxStatus.PENDING, 0, now.get(), now.get(), "");
		new JdbcOutboxStore(jdbc, "sys_tx_outbox", false).insert(evt);

		OutboxRelay failingRelay = new OutboxRelay(outboxStore, e -> {
			throw new RuntimeException("mq-down");
		}, "w1", 10, 2, 1000, 5000, 60_000, mutableClock);

		// 第 1 次失败 -> retryCount=1, 退避 1s
		assertThat(failingRelay.pollOnce()).isZero();
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.isEqualTo(OutboxStatus.PENDING.name());
		// 退避期未到，不会提前重投
		assertThat(failingRelay.pollOnce()).isZero();

		// 推进 1s -> 第 2 次失败 -> retryCount=2, 退避 2s
		now.set(now.get().plusSeconds(1));
		assertThat(failingRelay.pollOnce()).isZero();
		assertThat(jdbc.queryForObject("SELECT retry_count FROM sys_tx_outbox WHERE id = ?", Integer.class, evt.id()))
			.isEqualTo(2);

		// 推进 2s -> 第 3 次失败（超过 maxRetries=2）-> DEAD
		now.set(now.get().plusSeconds(2));
		assertThat(failingRelay.pollOnce()).isZero();
		assertThat(jdbc.queryForObject("SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.isEqualTo(OutboxStatus.DEAD.name());
		assertThat(jdbc.queryForObject("SELECT last_error FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.contains("mq-down");
	}

	@Test
	@DisplayName("SeataXidBridge 绑定与恢复 XID 上下文")
	void seataXidBridgeRoundTrip() {
		assertThat(SeataXidBridge.currentXid()).isNull();
		String prev = SeataXidBridge.bindXid("192.168.1.1:8091:123456");
		assertThat(prev).isNull();
		assertThat(SeataXidBridge.currentXid()).isEqualTo("192.168.1.1:8091:123456");
		SeataXidBridge.restoreXid(prev);
		assertThat(SeataXidBridge.currentXid()).isNull();
	}

	@Test
	@DisplayName("Oracle 语义：ResultSet 返回 null last_error 映射为空串且零 NPE")
	void mapRowNormalizesNullLastErrorToEmptyString() throws Exception {
		Instant ts = Instant.parse("2026-12-26T00:00:00Z");
		ResultSet rs = Mockito.mock(ResultSet.class);
		Mockito.when(rs.getString("id")).thenReturn("evt-oracle-1");
		Mockito.when(rs.getString("topic")).thenReturn("order.created");
		Mockito.when(rs.getString("tag")).thenReturn(null);
		Mockito.when(rs.getString("aggregate_type")).thenReturn("order");
		Mockito.when(rs.getString("aggregate_id")).thenReturn("o-oracle-1");
		Mockito.when(rs.getString("tenant_id")).thenReturn(null);
		Mockito.when(rs.getString("payload")).thenReturn("{\"ok\":true}");
		Mockito.when(rs.getString("headers")).thenReturn(null);
		Mockito.when(rs.getString("status")).thenReturn(OutboxStatus.PENDING.name());
		Mockito.when(rs.getInt("retry_count")).thenReturn(0);
		Mockito.when(rs.getTimestamp("next_retry_at")).thenReturn(Timestamp.from(ts));
		Mockito.when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(ts));
		Mockito.when(rs.getString("last_error")).thenReturn(null);

		OutboxEvent mapped = JdbcOutboxStore.mapRow(rs);
		assertThat(mapped.id()).isEqualTo("evt-oracle-1");
		assertThat(mapped.tag()).isEmpty();
		assertThat(mapped.tenantId()).isEmpty();
		assertThat(mapped.headers()).isEmpty();
		assertThat(mapped.lastError()).isNotNull().isEmpty();
	}

	@Test
	@DisplayName("Oracle 语义：可空 last_error 列在 MODE=Oracle 下入队、认领、重试与标记已发全链路无 ORA-01400/NPE")
	void oracleModeNullableLastErrorRoundTrip() {
		String oracleDb = "outbox_oracle_" + UUID.randomUUID().toString().replace("-", "");
		DriverManagerDataSource oracleDs = new DriverManagerDataSource(
			"jdbc:h2:mem:" + oracleDb + ";DB_CLOSE_DELAY=-1;MODE=Oracle", "sa", "");
		JdbcTemplate oracleJdbc = new JdbcTemplate(oracleDs);
		JdbcOutboxStore oracleStore = new JdbcOutboxStore(oracleJdbc, "sys_tx_outbox", false);
		// H2 MODE=Oracle 会把 '' 转为 NULL；createTableDdl() 须保证 last_error 可空以兼容 Oracle
		oracleJdbc.execute(oracleStore.createTableDdl());

		Instant now = Instant.parse("2026-12-26T01:00:00Z");
		OutboxEvent evt = new OutboxEvent(
			"evt-ora-rt-1", "order.created", "paid", "order", "o-ora-1", "t-1",
			"{\"id\":\"o-ora-1\"}", Map.of("k", "v"), OutboxStatus.PENDING, 0, now, now, "");
		oracleStore.insert(evt);

		// 验证 Oracle 模式下写入 '' 实际落库为 NULL，认领后 lastError 归为空串而非 null
		assertThat(oracleJdbc.queryForObject(
			"SELECT last_error FROM sys_tx_outbox WHERE id = ?", String.class, evt.id())).isNull();
		List<OutboxEvent> claimed = oracleStore.claimBatch("w-ora", 10, now);
		assertThat(claimed).hasSize(1);
		assertThat(claimed.get(0).lastError()).isNotNull().isEmpty();

		// 重试记录错误后再认领并 markSent 清空 last_error（Oracle 下为 NULL，不触发 NOT NULL 违例）
		oracleStore.markRetry(evt.id(), "w-ora", 1, now, "temp-err");
		assertThat(oracleJdbc.queryForObject(
			"SELECT last_error FROM sys_tx_outbox WHERE id = ?", String.class, evt.id())).isEqualTo("temp-err");
		assertThat(oracleStore.claimBatch("w-ora", 10, now)).hasSize(1);
		oracleStore.markSent(evt.id(), "w-ora", now.plusSeconds(1));
		assertThat(oracleJdbc.queryForObject(
			"SELECT status FROM sys_tx_outbox WHERE id = ?", String.class, evt.id()))
			.isEqualTo(OutboxStatus.SENT.name());
		assertThat(oracleJdbc.queryForObject(
			"SELECT last_error FROM sys_tx_outbox WHERE id = ?", String.class, evt.id())).isNull();
	}
}
