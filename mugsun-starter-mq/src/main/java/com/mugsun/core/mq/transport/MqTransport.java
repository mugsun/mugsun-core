package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;

/**
 * 消息传输扩展点：默认提供进程内分发与可选 Redis Stream，接入 RocketMQ / RabbitMQ / Kafka 时实现本接口注册为 Bean 即可替换。
 */
public interface MqTransport {

	/** 发送一条消息，返回消息标识 */
	String send(MqMessage message);

	/** 订阅指定主题（已拼接前缀） */
	void subscribe(String topic, MqConsumer consumer);
}
