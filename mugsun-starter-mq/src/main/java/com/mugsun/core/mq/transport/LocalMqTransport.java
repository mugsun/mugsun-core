package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 进程内消息传输：用于单体部署、本地开发与单元测试；发布消息时按订阅顺序同步投递，单个消费者异常不影响其余订阅者。
 */
public class LocalMqTransport implements MqTransport {

	private static final Logger log = LoggerFactory.getLogger(LocalMqTransport.class);

	private final Map<String, List<MqConsumer>> subscribers = new ConcurrentHashMap<>();

	@Override
	public String send(MqMessage message) {
		return dispatch(message, false);
	}

	@Override
	public String sendChecked(MqMessage message) {
		return dispatch(message, true);
	}

	private String dispatch(MqMessage message, boolean checked) {
		boolean delivered = false;
		RuntimeException failure = null;
		List<MqConsumer> consumers = subscribers.get(message.topic());
		if (consumers != null) {
			for (MqConsumer consumer : consumers) {
				try {
					if (checked && !consumer.matches(message)) {
						continue;
					}
					consumer.onMessage(message);
					delivered = true;
				} catch (RuntimeException e) {
					log.error("本地 MQ 消费者处理消息失败：topic={} id={} errorType={}",
						message.topic(), message.id(), e.getClass().getName(), e);
					if (checked && failure == null) {
						failure = e;
					}
				}
			}
		}
		if (failure != null) {
			throw failure;
		}
		if (checked && !delivered) {
			throw new IllegalStateException("本地 MQ 没有匹配的订阅者：topic=" + message.topic());
		}
		return message.id();
	}

	@Override
	public void subscribe(String topic, MqConsumer consumer) {
		subscribers.computeIfAbsent(topic, ignored -> new CopyOnWriteArrayList<>()).add(consumer);
	}
}
