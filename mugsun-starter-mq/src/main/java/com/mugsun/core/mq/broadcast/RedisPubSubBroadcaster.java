package com.mugsun.core.mq.broadcast;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 基于 Redis Pub/Sub 的集群广播通道：全集群所有在线实例实时收到频道事件，用于缓存与规则热失效广播。
 */
public class RedisPubSubBroadcaster implements MqBroadcaster, SmartLifecycle, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(RedisPubSubBroadcaster.class);

	private final StringRedisTemplate redis;
	private final String channelPrefix;
	private final RedisMessageListenerContainer container;
	private final Map<String, List<Consumer<String>>> listeners = new ConcurrentHashMap<>();
	private final AtomicBoolean running = new AtomicBoolean(false);

	public RedisPubSubBroadcaster(StringRedisTemplate redis, String channelPrefix) {
		this.redis = Objects.requireNonNull(redis, "redis must not be null");
		this.channelPrefix = channelPrefix == null ? "" : channelPrefix;
		RedisConnectionFactory connectionFactory = Objects.requireNonNull(
			redis.getConnectionFactory(), "StringRedisTemplate.connectionFactory must not be null");
		this.container = new RedisMessageListenerContainer();
		this.container.setConnectionFactory(connectionFactory);
		this.container.afterPropertiesSet();
	}

	@Override
	public void publish(String channel, String payload) {
		redis.convertAndSend(qualify(channel), payload == null ? "" : payload);
	}

	@Override
	public void subscribe(String channel, Consumer<String> listener) {
		Objects.requireNonNull(listener, "listener must not be null");
		String qualified = qualify(channel);
		boolean first = false;
		List<Consumer<String>> list = listeners.get(qualified);
		if (list == null) {
			List<Consumer<String>> created = new CopyOnWriteArrayList<>();
			List<Consumer<String>> existing = listeners.putIfAbsent(qualified, created);
			if (existing == null) {
				list = created;
				first = true;
			} else {
				list = existing;
			}
		}
		list.add(listener);
		if (first) {
			MessageListener adapter = (message, pattern) -> {
				String body = new String(message.getBody(), StandardCharsets.UTF_8);
				dispatch(qualified, body);
			};
			container.addMessageListener(adapter, new ChannelTopic(qualified));
		}
	}

	private void dispatch(String qualified, String payload) {
		List<Consumer<String>> group = listeners.get(qualified);
		if (group == null) {
			return;
		}
		for (Consumer<String> listener : group) {
			try {
				listener.accept(payload);
			} catch (RuntimeException e) {
				log.error("Redis Pub/Sub 广播监听器执行失败：channel={}", qualified, e);
			}
		}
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

	@Override
	public void start() {
		if (running.compareAndSet(false, true)) {
			container.start();
		}
	}

	@Override
	public void stop() {
		if (running.compareAndSet(true, false)) {
			container.stop();
		}
	}

	@Override
	public boolean isRunning() {
		return running.get() && container.isRunning();
	}

	@Override
	public void close() {
		stop();
		try {
			container.destroy();
		} catch (Exception e) {
			log.debug("关闭 RedisPubSubBroadcaster 容器异常", e);
		}
	}
}
