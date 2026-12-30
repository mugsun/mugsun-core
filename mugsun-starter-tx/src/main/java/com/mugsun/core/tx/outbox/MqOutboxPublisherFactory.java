package com.mugsun.core.tx.outbox;

import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 隔离 {@code mugsun-starter-mq} 类引用的桥接工厂：当应用同时启用 MQ 时自动将 Outbox 事件发往 {@link MqTemplate}。
 */
final class MqOutboxPublisherFactory {

	private static final Logger log = LoggerFactory.getLogger(MqOutboxPublisherFactory.class);

	private MqOutboxPublisherFactory() {
	}

	static OutboxPublisher from(MqTemplate mqTemplate) {
		Objects.requireNonNull(mqTemplate, "mqTemplate must not be null");
		return event -> {
			Map<String, String> headers = new LinkedHashMap<>();
			if (event.headers() != null) {
				headers.putAll(event.headers());
			}
			if (event.tenantId() != null && !event.tenantId().isEmpty()) {
				headers.put("tenantId", event.tenantId());
			}
			if (event.aggregateType() != null && !event.aggregateType().isEmpty()) {
				headers.putIfAbsent("aggregateType", event.aggregateType());
			}
			MqMessage msg = new MqMessage(
				event.id(),
				event.topic(),
				event.tag(),
				event.aggregateId(),
				event.payload(),
				headers,
				event.createdAt().toEpochMilli());
			mqTemplate.sendChecked(msg);
			log.debug("Outbox 事件已投递 MQ topic={} tag={} id={}", event.topic(), event.tag(), event.id());
		};
	}
}
