package com.mugsun.core.datasource;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Objects;

/**
 * 基于 {@link StringRedisTemplate} 的跨实例写后即读粘滞存储实现。
 * 单独隔离为独立类：仅在应用类路径存在 Spring Data Redis 时才加载。
 */
public final class RedisWriteStickyStore implements WriteStickyStore {

	private final StringRedisTemplate redisTemplate;

	/**
	 * 构造 Redis 粘滞存储。
	 *
	 * @param redisTemplate Redis 字符串模板
	 */
	public RedisWriteStickyStore(StringRedisTemplate redisTemplate) {
		this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
	}

	@Override
	public void mark(String key, long ttlMs) {
		redisTemplate.opsForValue().set(key, "1", Duration.ofMillis(ttlMs));
	}

	@Override
	public boolean exists(String key) {
		return Boolean.TRUE.equals(redisTemplate.hasKey(key));
	}
}
