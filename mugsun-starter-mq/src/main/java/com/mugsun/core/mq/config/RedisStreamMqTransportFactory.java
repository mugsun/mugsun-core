package com.mugsun.core.mq.config;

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

	static MqTransport create(BeanFactory beanFactory, long maxLen) {
		ObjectProvider<StringRedisTemplate> provider = beanFactory.getBeanProvider(StringRedisTemplate.class);
		StringRedisTemplate redis = provider.getIfAvailable();
		return redis == null ? null : new RedisStreamMqTransport(redis, maxLen);
	}
}
