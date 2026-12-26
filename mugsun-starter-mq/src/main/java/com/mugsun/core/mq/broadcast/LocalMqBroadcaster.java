package com.mugsun.core.mq.broadcast;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 进程内广播通道：用于单体或无 Redis 环境，同步通知当前 JVM 内全部订阅者。
 */
public class LocalMqBroadcaster implements MqBroadcaster {

	private static final Logger log = LoggerFactory.getLogger(LocalMqBroadcaster.class);

	private final String channelPrefix;
	private final Map<String, List<Consumer<String>>> listeners = new ConcurrentHashMap<>();

	public LocalMqBroadcaster() {
		this("");
	}

	public LocalMqBroadcaster(String channelPrefix) {
		this.channelPrefix = channelPrefix == null ? "" : channelPrefix;
	}

	@Override
	public void publish(String channel, String payload) {
		String qualified = qualify(channel);
		List<Consumer<String>> group = listeners.get(qualified);
		if (group == null) {
			return;
		}
		for (Consumer<String> listener : group) {
			try {
				listener.accept(payload);
			} catch (RuntimeException e) {
				log.error("本地广播监听器执行失败：channel={}", qualified, e);
			}
		}
	}

	@Override
	public void subscribe(String channel, Consumer<String> listener) {
		listeners.computeIfAbsent(qualify(channel), ignored -> new CopyOnWriteArrayList<>()).add(listener);
	}

	private String qualify(String channel) {
		if (channel == null || channel.isBlank()) {
			throw new IllegalArgumentException("channel must not be blank");
		}
		if (channelPrefix.isEmpty() || channel.startsWith(channelPrefix)) {
			return channel;
		}
		return channelPrefix + channel;
	}
}
