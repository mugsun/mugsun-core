package com.mugsun.core.tx.outbox;

import com.mugsun.core.mq.config.MugsunMqAutoConfiguration;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@DisplayName("Transactional Outbox 自动装配（Spring Boot 4 排序与按需中继）")
class MugsunOutboxAutoConfigurationTest {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(
			MugsunOutboxAutoConfiguration.class,
			JdbcTemplateAutoConfiguration.class,
			MugsunMqAutoConfiguration.class
		))
		.withBean(DataSource.class, () -> mock(DataSource.class))
		.withPropertyValues(
			"mugsun.mq.enabled=true",
			"mugsun.mq.type=local",
			"mugsun.tx.outbox.enabled=true",
			"mugsun.tx.outbox.poll-interval-ms=60000"
		);

	@ParameterizedTest
	@ValueSource(strings = {"none", "matching", "other", "nonJdbc"})
	void scheduledClaimLocksAndCommitsBeforePublish(String manager) throws Exception {
		var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
		AtomicReference<String> claimSql = new AtomicReference<>();
		AtomicBoolean committed = new AtomicBoolean();
		AtomicBoolean usedManager = new AtomicBoolean();
		CompletableFuture<Boolean> published = new CompletableFuture<>();
		JdbcTemplate jdbc = new JdbcTemplate(source) {
			@Override
			public <T> List<T> query(String sql, PreparedStatementSetter setter, RowMapper<T> mapper) {
				claimSql.set(sql);
				if (TransactionSynchronizationManager.isActualTransactionActive()
					&& TransactionSynchronizationManager.hasResource(source)) {
					TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
						@Override
						public void afterCommit() {
							committed.set(true);
						}
					});
				}
				return super.query(sql, setter, mapper);
			}
		};
		var runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunOutboxAutoConfiguration.class))
			.withPropertyValues("mugsun.tx.outbox.enabled=true", "mugsun.tx.outbox.batch-size=1",
				"mugsun.tx.outbox.poll-interval-ms=60000")
			.withBean(JdbcTemplate.class, () -> jdbc)
			.withBean(OutboxPublisher.class, () -> event -> published.complete(committed.get()
				&& !TransactionSynchronizationManager.isActualTransactionActive()
				&& !TransactionSynchronizationManager.hasResource(source)
				&& "PROCESSING".equals(jdbc.queryForObject("SELECT status FROM sys_tx_outbox", String.class))));
		if ("nonJdbc".equals(manager)) {
			runner = runner.withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
		} else if (!"none".equals(manager)) {
			var managed = "matching".equals(manager) ? source : new DriverManagerDataSource("jdbc:h2:mem:other");
			runner = runner.withBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(managed) {
				@Override
				protected void doCommit(DefaultTransactionStatus status) {
					super.doCommit(status);
					usedManager.set(true);
				}
			});
		}
		try (var keepAlive = source.getConnection()) {
			runner.run(ctx -> {
				var store = (JdbcOutboxStore) ctx.getBean(OutboxStore.class);
				jdbc.execute(store.createTableDdl());
				// H2 PostgreSQL 模式可以执行锁定 SQL，元数据仍自报 H2。
				ReflectionTestUtils.setField(store, "schema", new OutboxSchema(JdbcDialect.POSTGRES, true, true, false));
				ctx.getBean(OutboxTemplate.class).enqueueWithoutTransaction("t", "", "", "v1");
				boolean committedBeforePublish = published.get(10, TimeUnit.SECONDS);
				assertThat(claimSql.get()).endsWith("LIMIT 1 FOR UPDATE SKIP LOCKED");
				assertThat(committedBeforePublish).isTrue();
				assertThat(usedManager.get()).isEqualTo("matching".equals(manager));
			});
		}
	}

	@Test
	@DisplayName("已登记在 AutoConfiguration.imports 中")
	void registeredInAutoConfigurationImports() {
		assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
			.contains(MugsunOutboxAutoConfiguration.class.getName());
	}

	@Test
	@DisplayName("默认关闭时不装配任何 Outbox Bean")
	void disabledByDefaultRegistersZeroBeans() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
				MugsunOutboxAutoConfiguration.class,
				JdbcTemplateAutoConfiguration.class,
				MugsunMqAutoConfiguration.class
			))
			.withBean(DataSource.class, () -> mock(DataSource.class))
			.withPropertyValues("mugsun.mq.enabled=true", "mugsun.mq.type=local")
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).doesNotHaveBean(OutboxStore.class);
				assertThat(ctx).doesNotHaveBean(ProcessedEventStore.class);
				assertThat(ctx).doesNotHaveBean(IdempotentConsumerGuard.class);
				assertThat(ctx).doesNotHaveBean(OutboxPublisher.class);
				assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
				assertThat(ctx).doesNotHaveBean(OutboxTemplate.class);
			});
	}

	@Test
	@DisplayName("Spring Boot 4 排序下装配全部 6 个 Outbox Bean，且 OutboxPublisher 真实转发至 MqTemplate")
	void registersAllSixBeansAfterJdbcAndMqAndForwardsToMqTemplate() {
		MqTemplate mqTemplate = mock(MqTemplate.class);
		contextRunner
			.withBean(MqTemplate.class, () -> mqTemplate)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(JdbcTemplate.class);
				assertThat(ctx).hasSingleBean(OutboxStore.class);
				assertThat(ctx).hasSingleBean(ProcessedEventStore.class);
				assertThat(ctx).hasSingleBean(IdempotentConsumerGuard.class);
				assertThat(ctx).hasSingleBean(OutboxPublisher.class);
				assertThat(ctx).hasSingleBean(OutboxRelay.class);
				assertThat(ctx).hasSingleBean(OutboxTemplate.class);

				OutboxEvent event = new OutboxEvent(
					"evt-1", "mugsun.tenant.events", "TenantDeleted",
					"Tenant", "t-acme", "t-acme", "{\"tenantCode\":\"t-acme\"}",
					Map.of("traceId", "tr-1"), OutboxStatus.PENDING, 0,
					Instant.now(), Instant.now(), ""
				);
				ctx.getBean(OutboxPublisher.class).publish(event);

				ArgumentCaptor<MqMessage> captor = ArgumentCaptor.forClass(MqMessage.class);
				verify(mqTemplate).sendChecked(captor.capture());
				MqMessage sent = captor.getValue();
				assertThat(sent.id()).isEqualTo("evt-1");
				assertThat(sent.topic()).isEqualTo("mugsun.tenant.events");
				assertThat(sent.tag()).isEqualTo("TenantDeleted");
				assertThat(sent.key()).isEqualTo("t-acme");
				assertThat(sent.payload()).isEqualTo("{\"tenantCode\":\"t-acme\"}");
				assertThat(sent.headers())
					.containsEntry("traceId", "tr-1")
					.containsEntry("tenantId", "t-acme")
					.containsEntry("aggregateType", "Tenant");
			});
	}

	@Test
	@DisplayName("使用 MugsunMqAutoConfiguration 自动装配的真实 MqTemplate 时，全部 6 Bean 均成功装配")
	void wiresRealAutoConfiguredMqTemplateAfterMugsunMqAutoConfiguration() {
		contextRunner.run(ctx -> {
			assertThat(ctx).hasNotFailed();
			assertThat(ctx).hasSingleBean(MqTemplate.class);
			assertThat(ctx).hasSingleBean(OutboxStore.class);
			assertThat(ctx).hasSingleBean(ProcessedEventStore.class);
			assertThat(ctx).hasSingleBean(IdempotentConsumerGuard.class);
			assertThat(ctx).hasSingleBean(OutboxPublisher.class);
			assertThat(ctx).hasSingleBean(OutboxRelay.class);
			assertThat(ctx).hasSingleBean(OutboxTemplate.class);
		});
	}

	@Test
	@DisplayName("自动桥接本地 MQ 时，无订阅者或部分消费失败均向发布方抛错，其余订阅者仍收到消息")
	void localPublisherReportsMissingAndFailingConsumers() {
		contextRunner.withPropertyValues("mugsun.mq.topic-prefix=local:").run(ctx -> {
			OutboxPublisher publisher = ctx.getBean(OutboxPublisher.class);
			MqTemplate mq = ctx.getBean(MqTemplate.class);
			OutboxEvent event = OutboxEvent.pending("orders", "paid", "order", "o1", "", "{}", Map.of());
			assertThatThrownBy(() -> publisher.publish(event)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("local:orders");

			RuntimeException failure = new IllegalStateException("consumer failed");
			List<MqMessage> received = new ArrayList<>();
			mq.subscribe("orders", message -> { throw failure; });
			mq.subscribe("orders", received::add);
			assertThatThrownBy(() -> publisher.publish(event)).isSameAs(failure);
			assertThat(received).extracting(MqMessage::id).containsExactly(event.id());
			assertThat(received.getFirst().topic()).isEqualTo("local:orders");
			// 普通本地发送仍隔离异常。
			assertThat(mq.send("orders", "{}")).isNotBlank();
			assertThat(received).hasSize(2);
		});
	}

	@Test
	@DisplayName("AUTO 无 Redis 回退本地时，无订阅者同样报错")
	void autoFallbackUsesCheckedLocalDelivery() {
		contextRunner.withPropertyValues("mugsun.mq.type=auto").run(ctx -> {
			OutboxEvent event = OutboxEvent.pending("orders", "", "order", "o1", "", "{}", Map.of());
			OutboxPublisher publisher = ctx.getBean(OutboxPublisher.class);
			assertThatThrownBy(() -> publisher.publish(event)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("没有匹配的订阅者");
		});
	}

	@Test
	@DisplayName("relay-enabled=false 时保留存储、模板与幂等消费守卫，且不装配/不启动 OutboxRelay")
	void relayDisabledKeepsIdempotentGuardWithoutOutboxRelay() {
		contextRunner
			.withPropertyValues("mugsun.tx.outbox.relay-enabled=false")
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(OutboxStore.class);
				assertThat(ctx).hasSingleBean(ProcessedEventStore.class);
				assertThat(ctx).hasSingleBean(IdempotentConsumerGuard.class);
				assertThat(ctx).hasSingleBean(OutboxTemplate.class);
				assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
			});
	}

	@Test
	@DisplayName("容器无 MqTemplate 且无自定义 OutboxPublisher 时不注册空发器，也不启动空转 OutboxRelay")
	void doesNotRegisterStubPublisherOrRelayWhenMqTemplateAbsent() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
				MugsunOutboxAutoConfiguration.class,
				JdbcTemplateAutoConfiguration.class,
				MugsunMqAutoConfiguration.class
			))
			.withBean(DataSource.class, () -> mock(DataSource.class))
			.withPropertyValues(
				"mugsun.mq.enabled=false",
				"mugsun.tx.outbox.enabled=true"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(OutboxStore.class);
				assertThat(ctx).hasSingleBean(ProcessedEventStore.class);
				assertThat(ctx).hasSingleBean(IdempotentConsumerGuard.class);
				assertThat(ctx).hasSingleBean(OutboxTemplate.class);
				assertThat(ctx).doesNotHaveBean(OutboxPublisher.class);
				assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
			});
	}

	@Test
	@DisplayName("类路径不含 mugsun-starter-mq 时，搭配自定义 OutboxPublisher 仍可正常装配全部组件")
	void customPublisherWorksWithoutMqOnClasspath() {
		List<OutboxEvent> received = new ArrayList<>();
		OutboxPublisher customPublisher = received::add;
		new ApplicationContextRunner()
			.withClassLoader(new FilteredClassLoader("com.mugsun.core.mq"))
			.withConfiguration(AutoConfigurations.of(
				MugsunOutboxAutoConfiguration.class,
				JdbcTemplateAutoConfiguration.class
			))
			.withBean(DataSource.class, () -> mock(DataSource.class))
			.withBean(OutboxPublisher.class, () -> customPublisher)
			.withPropertyValues(
				"mugsun.tx.outbox.enabled=true",
				"mugsun.tx.outbox.poll-interval-ms=60000"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(OutboxStore.class);
				assertThat(ctx).hasSingleBean(OutboxPublisher.class);
				assertThat(ctx.getBean(OutboxPublisher.class)).isSameAs(customPublisher);
				assertThat(ctx).hasSingleBean(OutboxRelay.class);
				assertThat(ctx).hasSingleBean(OutboxTemplate.class);
			});
	}

	@Test
	@DisplayName("类路径缺少 spring-boot-jdbc 自动配置但手动提供 JdbcTemplate 时仍能安全装配")
	void worksWhenSpringBootJdbcAutoConfigAbsentWithManualJdbcTemplate() {
		JdbcTemplate manualJdbc = mock(JdbcTemplate.class);
		MqTemplate mqTemplate = mock(MqTemplate.class);
		new ApplicationContextRunner()
			.withClassLoader(new FilteredClassLoader("org.springframework.boot.jdbc"))
			.withConfiguration(AutoConfigurations.of(MugsunOutboxAutoConfiguration.class))
			.withBean(JdbcTemplate.class, () -> manualJdbc)
			.withBean(MqTemplate.class, () -> mqTemplate)
			.withPropertyValues(
				"mugsun.tx.outbox.enabled=true",
				"mugsun.tx.outbox.poll-interval-ms=60000"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(OutboxStore.class);
				assertThat(ctx).hasSingleBean(ProcessedEventStore.class);
				assertThat(ctx).hasSingleBean(IdempotentConsumerGuard.class);
				assertThat(ctx).hasSingleBean(OutboxPublisher.class);
				assertThat(ctx).hasSingleBean(OutboxRelay.class);
				assertThat(ctx).hasSingleBean(OutboxTemplate.class);
			});
	}

	@Test
	@DisplayName("无 JdbcTemplate 时不注册任何 Outbox Bean（含 OutboxPublisher）")
	void noBeansWhenJdbcTemplateMissing() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
				MugsunOutboxAutoConfiguration.class,
				MugsunMqAutoConfiguration.class
			))
			.withPropertyValues(
				"mugsun.mq.enabled=true",
				"mugsun.mq.type=local",
				"mugsun.tx.outbox.enabled=true"
			)
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).doesNotHaveBean(OutboxStore.class);
				assertThat(ctx).doesNotHaveBean(ProcessedEventStore.class);
				assertThat(ctx).doesNotHaveBean(IdempotentConsumerGuard.class);
				assertThat(ctx).doesNotHaveBean(OutboxPublisher.class);
				assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
				assertThat(ctx).doesNotHaveBean(OutboxTemplate.class);
			});
	}
}
