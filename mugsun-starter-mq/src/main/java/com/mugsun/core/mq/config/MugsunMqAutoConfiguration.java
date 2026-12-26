package com.mugsun.core.mq.config;

import com.mugsun.core.mq.broadcast.LocalMqBroadcaster;
import com.mugsun.core.mq.broadcast.MqBroadcaster;
import com.mugsun.core.mq.template.MqTemplate;
import com.mugsun.core.mq.transport.LocalMqTransport;
import com.mugsun.core.mq.transport.MqTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.util.ClassUtils;

/**
 * 消息队列自动配置：默认关闭，配置 {@code mugsun.mq.enabled=true} 后启用。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.mq", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(MqProperties.class)
public class MugsunMqAutoConfiguration {

	private static final Logger log = LoggerFactory.getLogger(MugsunMqAutoConfiguration.class);

	private static final String REDIS_TEMPLATE_CLASS = "org.springframework.data.redis.core.StringRedisTemplate";

	@Bean
	@ConditionalOnMissingBean
	public MqTransport mqTransport(MqProperties properties, BeanFactory beanFactory) {
		MqProperties.Type type = properties.getType();
		if (type == MqProperties.Type.LOCAL) {
			return new LocalMqTransport();
		}
		ClassLoader classLoader = beanFactory instanceof ConfigurableBeanFactory configurable
			? configurable.getBeanClassLoader() : null;
		MqTransport redis = ClassUtils.isPresent(REDIS_TEMPLATE_CLASS, classLoader)
			? RedisStreamMqTransportFactory.createTransport(beanFactory, properties) : null;
		if (redis != null) {
			return redis;
		}
		if (type == MqProperties.Type.REDIS) {
			throw new IllegalStateException("mugsun.mq.type=redis，但应用里找不到可用的 StringRedisTemplate 连接");
		}
		log.warn("应用里没有 Redis 连接，MQ 使用本地进程内分发（仅同实例生效）；跨服务请配置 Redis 或提供自定义 MqTransport Bean");
		return new LocalMqTransport();
	}

	@Bean
	@ConditionalOnMissingBean
	public MqBroadcaster mqBroadcaster(MqProperties properties, BeanFactory beanFactory) {
		MqProperties.Type type = properties.getType();
		if (type == MqProperties.Type.LOCAL) {
			return new LocalMqBroadcaster(properties.getBroadcastPrefix());
		}
		ClassLoader classLoader = beanFactory instanceof ConfigurableBeanFactory configurable
			? configurable.getBeanClassLoader() : null;
		MqBroadcaster redis = ClassUtils.isPresent(REDIS_TEMPLATE_CLASS, classLoader)
			? RedisStreamMqTransportFactory.createBroadcaster(beanFactory, properties) : null;
		if (redis != null) {
			return redis;
		}
		if (type == MqProperties.Type.REDIS) {
			throw new IllegalStateException("mugsun.mq.type=redis，但应用里找不到可用的 StringRedisTemplate 连接");
		}
		return new LocalMqBroadcaster(properties.getBroadcastPrefix());
	}

	@Bean
	@ConditionalOnMissingBean
	public MqTemplate mqTemplate(MqTransport transport, MqProperties properties) {
		return new MqTemplate(transport, properties.getTopicPrefix());
	}

	@Bean
	@ConditionalOnMissingBean
	public MqListenerRegistrar mqListenerRegistrar(ListableBeanFactory beanFactory, MqTemplate mqTemplate) {
		return new MqListenerRegistrar(beanFactory, mqTemplate);
	}
}
