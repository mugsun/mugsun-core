package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;

/**
 * 消息消费者函数接口。
 */
@FunctionalInterface
public interface MqConsumer {

	void onMessage(MqMessage message);

	/** 供本地严格投递区分标签过滤与实际消费。 */
	default boolean matches(MqMessage message) {
		return true;
	}
}
