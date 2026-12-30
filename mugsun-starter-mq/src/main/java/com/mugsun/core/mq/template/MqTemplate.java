package com.mugsun.core.mq.template;

import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.transport.MqConsumer;
import com.mugsun.core.mq.transport.MqTransport;

import java.util.Objects;

/**
 * 消息发送与订阅模板：统一拼接主题前缀，业务代码只依赖本类，不直接耦合具体 MQ 实现。
 */
public class MqTemplate {

	private final MqTransport transport;
	private final String topicPrefix;

	public MqTemplate(MqTransport transport, String topicPrefix) {
		this.transport = Objects.requireNonNull(transport, "transport must not be null");
		this.topicPrefix = topicPrefix == null ? "" : topicPrefix;
	}

	public String send(String topic, String payload) {
		return send(MqMessage.of(topic, payload));
	}

	public String send(String topic, String tag, String payload) {
		return send(MqMessage.of(topic, payload).withTag(tag));
	}

	public String send(MqMessage message) {
		Objects.requireNonNull(message, "message must not be null");
		MqMessage qualified = qualify(message);
		return transport.send(qualified);
	}

	/** 用于 Outbox 等需要确认投递的调用方，本地传输无匹配订阅者或消费失败时抛出异常。 */
	public String sendChecked(MqMessage message) {
		return transport.sendChecked(qualify(Objects.requireNonNull(message, "message must not be null")));
	}

	public void subscribe(String topic, MqConsumer consumer) {
		transport.subscribe(qualifyTopic(topic), consumer);
	}

	public void subscribe(String topic, String group, MqConsumer consumer) {
		if (group == null || group.isBlank()) {
			transport.subscribe(qualifyTopic(topic), consumer);
		} else {
			transport.subscribe(qualifyTopic(topic), group.trim(), consumer);
		}
	}

	public String qualifyTopic(String topic) {
		if (topic == null || topic.isBlank()) {
			throw new IllegalArgumentException("topic must not be blank");
		}
		if (topicPrefix.isEmpty() || topic.startsWith(topicPrefix)) {
			return topic;
		}
		return topicPrefix + topic;
	}

	private MqMessage qualify(MqMessage message) {
		String qualified = qualifyTopic(message.topic());
		if (qualified.equals(message.topic())) {
			return message;
		}
		return new MqMessage(message.id(), qualified, message.tag(), message.key(),
			message.payload(), message.headers(), message.timestamp());
	}
}
