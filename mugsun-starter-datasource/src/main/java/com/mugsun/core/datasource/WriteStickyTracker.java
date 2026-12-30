package com.mugsun.core.datasource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 跨请求写后即读（Read-Your-Own-Writes）主库粘滞窗口追踪器：
 *
 * <p>同一租户下同一操作人成功完成写请求后，记录 TTL（默认 2s，可配
 * {@code mugsun.datasource.read-replica.write-sticky-ms}）粘滞标记；窗口内的后续只读请求自动走主库。
 * 优先使用 {@link WriteStickyStore}（默认 Redis 实现）跨多副本共享，未配置或异常时无感降级到本地有界 TTL 缓存。
 */
public class WriteStickyTracker {

	private static final Logger log = LoggerFactory.getLogger(WriteStickyTracker.class);

	/** 默认粘滞存储键前缀 */
	public static final String KEY_PREFIX = "mugsun:rw:sticky:";

	private static final int MAX_LOCAL_ENTRIES = 10_000;

	private final WriteStickyStore remoteStore;
	private final ReadReplicaProperties properties;
	private final Clock clock;
	private final ConcurrentHashMap<String, Long> localExpiry = new ConcurrentHashMap<>();

	/**
	 * Spring 容器注入主构造器。
	 *
	 * @param remoteStoreProvider 可选远端粘滞存储提供器
	 * @param properties          读写分离配置
	 */
	@Autowired
	public WriteStickyTracker(ObjectProvider<WriteStickyStore> remoteStoreProvider, ReadReplicaProperties properties) {
		this(remoteStoreProvider == null ? null : remoteStoreProvider.getIfAvailable(), properties, Clock.systemUTC());
	}

	/**
	 * 直接参数构造器（便于编程式装配与单元测试）。
	 *
	 * @param remoteStore 可选远端粘滞存储实现（为 {@code null} 时使用本地有界 TTL 缓存）
	 * @param properties  读写分离配置
	 * @param clock       时钟（为 {@code null} 时默认 UTC 系统时钟）
	 */
	public WriteStickyTracker(WriteStickyStore remoteStore, ReadReplicaProperties properties, Clock clock) {
		this.remoteStore = remoteStore;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.clock = clock == null ? Clock.systemUTC() : clock;
	}

	/**
	 * 标记指定租户与操作人刚完成一次成功写操作，开启写后即读主库粘滞窗口。
	 *
	 * @param tenantId 租户标识（为空时使用配置的默认租户标识）
	 * @param actorId  操作人标识（为空时忽略）
	 */
	public void markWrite(String tenantId, String actorId) {
		long ttlMs = properties.getWriteStickyMs();
		if (ttlMs <= 0 || actorId == null || actorId.isBlank()) {
			return;
		}
		String key = buildKey(tenantId, actorId);
		if (remoteStore != null) {
			try {
				remoteStore.mark(key, ttlMs);
				return;
			} catch (RuntimeException ex) {
				log.debug("WriteSticky 远端存储写入失败，降级本地粘滞窗口：{}", ex.getClass().getSimpleName());
			}
		}
		putLocal(key, ttlMs);
	}

	/**
	 * 判断指定租户与操作人是否处于写后即读主库粘滞窗口内。
	 *
	 * @param tenantId 租户标识
	 * @param actorId  操作人标识
	 * @return {@code true} 表示窗口有效，应走主库
	 */
	public boolean isSticky(String tenantId, String actorId) {
		if (properties.getWriteStickyMs() <= 0 || actorId == null || actorId.isBlank()) {
			return false;
		}
		String key = buildKey(tenantId, actorId);
		if (checkLocal(key)) {
			return true;
		}
		if (remoteStore != null) {
			try {
				return remoteStore.exists(key);
			} catch (RuntimeException ex) {
				log.debug("WriteSticky 远端存储读取失败，回退本地粘滞窗口：{}", ex.getClass().getSimpleName());
			}
		}
		return false;
	}

	/** 清空本地回退缓存（供测试隔离使用）。 */
	public void clearLocal() {
		localExpiry.clear();
	}

	private void putLocal(String key, long ttlMs) {
		long now = clock.millis();
		if (localExpiry.size() >= MAX_LOCAL_ENTRIES) {
			localExpiry.entrySet().removeIf(e -> e.getValue() <= now);
			if (localExpiry.size() >= MAX_LOCAL_ENTRIES) {
				localExpiry.clear();
			}
		}
		localExpiry.put(key, now + ttlMs);
	}

	private boolean checkLocal(String key) {
		Long expiresAt = localExpiry.get(key);
		if (expiresAt == null) {
			return false;
		}
		if (expiresAt > clock.millis()) {
			return true;
		}
		localExpiry.remove(key, expiresAt);
		return false;
	}

	String buildKey(String tenantId, String actorId) {
		String prefix = properties.getWriteStickyKeyPrefix();
		String tenant = (tenantId == null || tenantId.isBlank())
			? properties.getDefaultTenantId()
			: tenantId.trim();
		return prefix + tenant + ":" + actorId.trim();
	}
}
