package com.mugsun.core.mq.config;

import com.mugsun.core.mq.broadcast.MqBroadcaster;
import com.mugsun.core.mq.broadcast.RedisPubSubBroadcaster;
import com.mugsun.core.mq.transport.MqTransport;
import com.mugsun.core.mq.transport.RedisStreamMqTransport;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 隔离 Redis 类引用的工厂：仅在类路径存在 {@code StringRedisTemplate} 时加载。
 */
final class RedisStreamMqTransportFactory {

	private RedisStreamMqTransportFactory() {
	}

	static MqTransport createTransport(BeanFactory beanFactory, MqProperties properties) {
		ObjectProvider<StringRedisTemplate> provider = beanFactory.getBeanProvider(StringRedisTemplate.class);
		StringRedisTemplate redis = provider.getIfAvailable();
		if (redis == null) {
			return null;
		}
		RedisStreamMqTransport.Options options = new RedisStreamMqTransport.Options(
			properties.getStreamMaxLen(),
			properties.getConsumerGroup(),
			properties.getConsumerName(),
			properties.getPollBatchSize(),
			properties.getPollBlockMs(),
			properties.getMaxRetries(),
			properties.getRetryDelayMs(),
			properties.getClaimIdleMs(),
			properties.getClaimIntervalMs(),
			properties.getDlqSuffix());
		return new RedisStreamMqTransport(redis, options);
	}

	static MqBroadcaster createBroadcaster(BeanFactory beanFactory, MqProperties properties) {
		ObjectProvider<StringRedisTemplate> provider = beanFactory.getBeanProvider(StringRedisTemplate.class);
		StringRedisTemplate redis = provider.getIfAvailable();
		return redis == null ? null : new RedisPubSubBroadcaster(redis, properties.getBroadcastPrefix());
	}
}
