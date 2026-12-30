package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;

/**
 * 消息传输扩展点：默认提供进程内分发与 Redis Stream 消费组实现，接入 RocketMQ / RabbitMQ / Kafka 时实现本接口注册为 Bean 即可替换。
 */
public interface MqTransport {

	/** 发送一条消息，返回消息标识 */
	String send(MqMessage message);

	/** 发布失败时向调用方抛出异常。由中间件接管的传输沿用原发送语义。 */
	default String sendChecked(MqMessage message) {
		return send(message);
	}

	/** 使用默认消费组订阅指定主题（已拼接前缀） */
	void subscribe(String topic, MqConsumer consumer);

	/** 使用指定消费组订阅指定主题（已拼接前缀）；未覆写时退回默认消费组 */
	default void subscribe(String topic, String group, MqConsumer consumer) {
		subscribe(topic, consumer);
	}
}
