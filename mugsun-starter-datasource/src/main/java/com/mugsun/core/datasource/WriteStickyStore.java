package com.mugsun.core.datasource;

/**
 * 跨实例共享的写后即读粘滞窗口存储 SPI：默认在存在 {@code StringRedisTemplate} 时自动装配 Redis 实现，
 * 也可由应用自定义其他远程存储实现；缺失或异常时由 {@link WriteStickyTracker} 无感降级本地有界 TTL 缓存。
 */
public interface WriteStickyStore {

	/**
	 * 写入带过期时间的粘滞标记。
	 *
	 * @param key   粘滞键
	 * @param ttlMs 有效期毫秒数（须大于 0）
	 */
	void mark(String key, long ttlMs);

	/**
	 * 判断粘滞标记是否存在且未过期。
	 *
	 * @param key 粘滞键
	 * @return {@code true} 表示仍处于粘滞窗口内
	 */
	boolean exists(String key);
}
