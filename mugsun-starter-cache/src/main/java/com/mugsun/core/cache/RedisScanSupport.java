package com.mugsun.core.cache;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Redis SCAN 遍历：按 pattern 分批取键，避免 KEYS 在生产 keyspace 上阻塞（KEYS 是 O(N) 且会卡住单线程 Redis）。
 */
public final class RedisScanSupport {

	/** 每批条数，与 boot 侧原实现一致；key 多时按 cursor 续扫，不需要调大。 */
	private static final int SCAN_COUNT = 200;

	private RedisScanSupport() {
	}

	public static List<String> scan(StringRedisTemplate redis, String pattern) {
		List<String> keys = new ArrayList<>();
		try (Cursor<String> cursor = redis.scan(
			ScanOptions.scanOptions().match(pattern).count(SCAN_COUNT).build())) {
			cursor.forEachRemaining(keys::add);
		}
		return keys;
	}
}
