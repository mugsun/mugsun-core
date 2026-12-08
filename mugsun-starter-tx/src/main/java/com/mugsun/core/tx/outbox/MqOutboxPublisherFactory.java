package com.mugsun.core.tx.outbox;

import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 隔离 {@code mugsun-starter-mq} 类引用的桥接工厂：当应用同时启用 MQ 时自动将 Outbox 事件发往 {@link MqTemplate}。
 */
final class MqOutboxPublisherFactory {

	private MqOutboxPublisherFactory() {
	}

	static OutboxPublisher tryCreate(BeanFactory beanFactory) {
		ObjectProvider<MqTemplate> provider = beanFactory.getBeanProvider(MqTemplate.class);
		MqTemplate mq = provider.getIfAvailable();
		if (mq == null) {
			return null;
		}
		return event -> {
			Map<String, String> headers = new LinkedHashMap<>(event.headers());
			if (!event.tenantId().isEmpty()) {
				headers.putIfAbsent("tenantId", event.tenantId());
			}
			if (!event.aggregateType().isEmpty()) {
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
			mq.send(msg);
		};
	}
}
