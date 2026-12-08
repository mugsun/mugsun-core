package com.mugsun.core.tx.outbox;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.ClassUtils;

/**
 * Transactional Outbox 自动配置：默认关闭，配置 {@code mugsun.tx.outbox.enabled=true} 且存在 {@link JdbcTemplate} 时启用。
 */
@AutoConfiguration
@ConditionalOnClass(JdbcTemplate.class)
@ConditionalOnProperty(prefix = "mugsun.tx.outbox", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OutboxProperties.class)
public class MugsunOutboxAutoConfiguration {

	private static final String MQ_TEMPLATE_CLASS = "com.mugsun.core.mq.template.MqTemplate";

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
	public OutboxPublisher outboxPublisher(BeanFactory beanFactory) {
		ClassLoader cl = beanFactory instanceof ConfigurableBeanFactory cbf ? cbf.getBeanClassLoader() : getClass().getClassLoader();
		if (ClassUtils.isPresent(MQ_TEMPLATE_CLASS, cl)) {
			OutboxPublisher mqPublisher = MqOutboxPublisherFactory.tryCreate(beanFactory);
			if (mqPublisher != null) {
				return mqPublisher;
			}
		}
		return event -> {
			throw new IllegalStateException("未配置 OutboxPublisher 或 MqTemplate Bean，无法投递 Outbox 事件：" + event.topic());
		};
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnBean(OutboxStore.class)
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
