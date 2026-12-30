package com.mugsun.core.tx.outbox;

import com.mugsun.core.mq.config.MugsunMqAutoConfiguration;
import com.mugsun.core.mq.template.MqTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Transactional Outbox 自动配置：默认关闭，配置 {@code mugsun.tx.outbox.enabled=true} 且存在 {@link JdbcTemplate} 时启用。
 *
 * <p>显式排在 {@link JdbcTemplateAutoConfiguration} 与 {@link MugsunMqAutoConfiguration} 之后求值，确保
 * {@link JdbcTemplate} 与 {@link MqTemplate} 就绪后再装配存储、幂等消费守卫、MQ 转发器、中继器与模板；
 * 仅消费域可设置 {@code mugsun.tx.outbox.relay-enabled=false} 关闭中继轮询。
 */
@AutoConfiguration(after = {JdbcTemplateAutoConfiguration.class, MugsunMqAutoConfiguration.class})
@ConditionalOnClass(JdbcTemplate.class)
@ConditionalOnProperty(prefix = "mugsun.tx.outbox", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OutboxProperties.class)
public class MugsunOutboxAutoConfiguration {

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(name = "com.mugsun.core.mq.template.MqTemplate")
	static class MqOutboxPublisherConfiguration {

		@Bean
		@ConditionalOnMissingBean(OutboxPublisher.class)
		@ConditionalOnBean({JdbcTemplate.class, MqTemplate.class})
		OutboxPublisher mqOutboxPublisher(MqTemplate mqTemplate) {
			return MqOutboxPublisherFactory.from(mqTemplate);
		}
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean(JdbcTemplate.class)
	public OutboxStore outboxStore(JdbcTemplate jdbcTemplate, OutboxProperties properties) {
		return new JdbcOutboxStore(jdbcTemplate, properties.getTableName());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean(JdbcTemplate.class)
	public ProcessedEventStore processedEventStore(JdbcTemplate jdbcTemplate, OutboxProperties properties) {
		return new JdbcProcessedEventStore(jdbcTemplate, properties.getProcessedTableName());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean(ProcessedEventStore.class)
	public IdempotentConsumerGuard idempotentConsumerGuard(ProcessedEventStore store) {
		return new IdempotentConsumerGuard(store);
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean({OutboxStore.class, OutboxPublisher.class})
	@ConditionalOnProperty(prefix = "mugsun.tx.outbox", name = "relay-enabled", havingValue = "true", matchIfMissing = true)
	public OutboxRelay outboxRelay(OutboxStore store, OutboxPublisher publisher, OutboxProperties properties) {
		return new OutboxRelay(
			store,
			publisher,
			properties.getBatchSize(),
			properties.getMaxRetries(),
			properties.getBaseBackoffMs(),
			properties.getPollIntervalMs(),
			properties.getLockTimeoutMs());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean(OutboxStore.class)
	public OutboxTemplate outboxTemplate(OutboxStore store, ObjectProvider<OutboxRelay> relayProvider) {
		return new OutboxTemplate(store, relayProvider.getIfAvailable());
	}
}
