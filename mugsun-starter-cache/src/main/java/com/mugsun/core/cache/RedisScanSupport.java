package com.mugsun.core.cache;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Redis SCAN 遍历：按 pattern 分批取键，避免 KEYS 在生产 keyspace 上阻塞（KEYS 是 O(N) 且会卡住单线程 Redis）。
 */
public final class RedisScanSupport {

	/** 每批扫描条数；key 数量多时按 cursor 续扫。 */
	private static final int SCAN_COUNT = 200;

	private RedisScanSupport() {
	}

	/** 返回全部匹配键。大键空间建议使用带批次回调的重载。 */
	public static List<String> scan(StringRedisTemplate redis, String pattern) {
		return scanKeys(redis, pattern);
	}

	/** 使用默认批次大小，返回全部匹配键。 */
	public static List<String> scanKeys(StringRedisTemplate redis, String pattern) {
		return scanKeys(redis, pattern, SCAN_COUNT);
	}

	/** 使用指定的 SCAN COUNT 提示，返回全部匹配键，保留扫描顺序和重复键。 */
	public static List<String> scanKeys(StringRedisTemplate redis, String pattern, int count) {
		List<String> keys = new ArrayList<>();
		scan(redis, pattern, count, keys::addAll);
		return keys;
	}

	/**
	 * 收集有限数量的键。
	 *
	 * @param redis Redis 模板
	 * @param pattern 匹配模式
	 * @param count 正数，SCAN COUNT 提示和批次大小
	 * @param maxKeys 最多返回的键数，零表示不扫描
	 * @return 匹配键列表，保留扫描顺序和重复键
	 */
	public static List<String> scanKeys(StringRedisTemplate redis, String pattern, int count, int maxKeys) {
		List<String> keys = new ArrayList<>();
		scan(redis, pattern, count, maxKeys, keys::addAll);
		return keys;
	}

	/** 使用默认批次大小，分批处理全部匹配键。 */
	public static void scan(StringRedisTemplate redis, String pattern, Consumer<List<String>> batchConsumer) {
		scan(redis, pattern, SCAN_COUNT, batchConsumer);
	}

	/** 分批处理全部匹配键，每批最多 {@code batchSize} 个。 */
	public static void scan(StringRedisTemplate redis, String pattern, int batchSize,
			Consumer<List<String>> batchConsumer) {
		scan(redis, pattern, batchSize, Long.MAX_VALUE, batchConsumer);
	}

	/**
	 * 按扫描顺序同步交付独立批次，内存占用与批次大小成正比。到达上限或回调抛出异常即关闭游标。
	 * Redis 的 COUNT 仅为提示，交付给回调的批次仍严格遵守大小限制。
	 *
	 * @param redis Redis 模板
	 * @param pattern 匹配模式
	 * @param batchSize 每批最大键数，必须为正
	 * @param maxKeys 总键数上限，重复键也计入，零表示不扫描
	 * @param batchConsumer 接收非空批次的回调
	 * @throws IllegalArgumentException 批次大小非正或总键数上限为负
	 */
	public static void scan(StringRedisTemplate redis, String pattern, int batchSize, long maxKeys,
			Consumer<List<String>> batchConsumer) {
		Objects.requireNonNull(redis, "redis");
		Objects.requireNonNull(pattern, "pattern");
		Objects.requireNonNull(batchConsumer, "batchConsumer");
		if (batchSize <= 0 || maxKeys < 0) {
			throw new IllegalArgumentException("batchSize 必须为正，maxKeys 不能为负");
		}
		if (maxKeys == 0) {
			return;
		}
		var options = ScanOptions.scanOptions().match(pattern).count(Math.min(batchSize, maxKeys)).build();
		try (Cursor<String> cursor = redis.scan(options)) {
			List<String> batch = new ArrayList<>();
			long remaining = maxKeys;
			while (remaining > 0 && cursor.hasNext()) {
				batch.add(cursor.next());
				remaining--;
				if (batch.size() == batchSize) {
					batchConsumer.accept(batch);
					batch = new ArrayList<>();
				}
			}
			if (!batch.isEmpty()) {
				batchConsumer.accept(batch);
			}
		}
	}
}
