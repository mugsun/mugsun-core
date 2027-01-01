package com.mugsun.core.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 线程安全的进程内缓存。容量按条目数限制，过期时间从最近一次写入算起，读取不续期。
 * 可选择缓存空结果，以免反复加载不存在的数据。空结果也占一个条目。
 *
 * @param <K> 键类型
 * @param <V> 值类型
 */
public final class BoundedLocalCache<K, V> {

	private static final Object NEGATIVE = new Object();

	private final Cache<K, Object> cache;
	private final ConcurrentHashMap<K, Flight<V>> flights = new ConcurrentHashMap<>();
	private final long maxSize;
	private final boolean cacheNullValues;
	private final AtomicLong loadSuccesses = new AtomicLong();
	private final AtomicLong loadFailures = new AtomicLong();

	private BoundedLocalCache(Builder<?, ?> builder) {
		this.maxSize = builder.maxSize;
		this.cacheNullValues = builder.cacheNullValues;
		Caffeine<Object, Object> caffeine = Caffeine.newBuilder()
			.maximumSize(maxSize).ticker(builder.nanoClock::getAsLong).recordStats();
		if (builder.synchronousMaintenance) {
			caffeine.executor(Runnable::run);
		}
		long ttl = builder.ttlNanos;
		long negativeTtl = builder.negativeTtlNanos == 0 ? ttl : builder.negativeTtlNanos;
		this.cache = caffeine.expireAfter(new Expiry<K, Object>() {
			@Override
			public long expireAfterCreate(K key, Object value, long currentTime) {
				return value == NEGATIVE ? negativeTtl : ttl;
			}

			@Override
			public long expireAfterUpdate(K key, Object value, long currentTime, long currentDuration) {
				return expireAfterCreate(key, value, currentTime);
			}

			@Override
			public long expireAfterRead(K key, Object value, long currentTime, long currentDuration) {
				return currentDuration;
			}
		}).build();
	}

	/**
	 * 创建只缓存非空结果的缓存。
	 *
	 * @param <K> 键类型
	 * @param <V> 值类型
	 * @param maxSize 最大条目数，必须为正
	 * @param ttl 写入后的有效期，必须为正
	 * @return 空缓存
	 */
	public static <K, V> BoundedLocalCache<K, V> of(long maxSize, Duration ttl) {
		return BoundedLocalCache.<K, V>builder().maxSize(maxSize).ttl(ttl).build();
	}

	/**
	 * 创建构建器，必须显式设置容量和有效期。
	 *
	 * @param <K> 键类型
	 * @param <V> 值类型
	 * @return 新构建器
	 */
	public static <K, V> Builder<K, V> builder() {
		return new Builder<>();
	}

	/**
	 * 查询或原子加载。同一键在加载期间共享结果（包括不缓存的空结果）或异常。
	 * 加载异常原样抛出且不缓存。加载函数不应递归更新本缓存。
	 *
	 * @param key 非空键
	 * @param loader 未命中时调用的加载函数
	 * @return 缓存或加载的值，空结果返回 {@code null}
	 * @throws IllegalStateException 同一线程递归加载相同的键
	 */
	public V getOrLoad(K key, Function<? super K, ? extends V> loader) {
		Objects.requireNonNull(key, "key");
		Objects.requireNonNull(loader, "loader");
		Object cached = cache.getIfPresent(key);
		if (cached != null) {
			return decode(cached);
		}
		Flight<V> flight = new Flight<>();
		Flight<V> current = flights.putIfAbsent(key, flight);
		if (current != null) {
			return current.await();
		}
		try {
			// 未命中到取得加载权之间可能已有写入。原子复查并保留与 put/invalidate 的互斥。
			V result = decode(cache.asMap().compute(key, (k, existing) ->
				existing != null ? existing : load(k, loader)));
			flight.result.complete(result);
			return result;
		} catch (RuntimeException | Error ex) {
			// 包一层，确保加载函数自己抛出的 CompletionException 也能原样交给等待者。
			flight.result.completeExceptionally(new CompletionException(ex));
			throw ex;
		} finally {
			flights.remove(key, flight);
		}
	}

	private Object load(K key, Function<? super K, ? extends V> loader) {
		try {
			V value = loader.apply(key);
			loadSuccesses.incrementAndGet();
			return value == null && cacheNullValues ? NEGATIVE : value;
		} catch (RuntimeException | Error ex) {
			loadFailures.incrementAndGet();
			throw ex;
		}
	}

	private static final class Flight<V> {
		private final Thread owner = Thread.currentThread();
		private final CompletableFuture<V> result = new CompletableFuture<>();

		V await() {
			if (owner == Thread.currentThread()) {
				throw new IllegalStateException("不能递归加载同一个缓存键");
			}
			try {
				return result.join();
			} catch (CompletionException ex) {
				if (ex.getCause() instanceof Error error) {
					throw error;
				}
				throw (RuntimeException) ex.getCause();
			}
		}
	}

	@SuppressWarnings("unchecked")
	private V decode(Object value) {
		// 写入路径只允许 V 或内部空值标记。
		return value == NEGATIVE ? null : (V) value;
	}

	/**
	 * 只查询缓存，不触发加载。
	 *
	 * @param key 非空键
	 * @return 未命中或命中空结果时返回空的 Optional
	 */
	public Optional<V> getIfPresent(K key) {
		Objects.requireNonNull(key, "key");
		return Optional.ofNullable(decode(cache.getIfPresent(key)));
	}

	/**
	 * 写入结果并重新计算有效期。
	 *
	 * @param key 非空键
	 * @param value 缓存值，传入 {@code null} 等同于 {@link #putNegative(Object)}
	 */
	public void put(K key, V value) {
		Objects.requireNonNull(key, "key");
		if (value == null && !cacheNullValues) {
			cache.invalidate(key);
		} else {
			cache.put(key, value == null ? NEGATIVE : value);
		}
	}

	/**
	 * 写入空结果。关闭空值缓存时只移除旧值。
	 *
	 * @param key 非空键
	 */
	public void putNegative(K key) {
		put(key, null);
	}

	/**
	 * 移除指定键的条目，包括空结果。
	 *
	 * @param key 非空键
	 */
	public void invalidate(K key) {
		Objects.requireNonNull(key, "key");
		cache.invalidate(key);
	}

	/** 清空所有条目。 */
	public void invalidateAll() {
		cache.invalidateAll();
	}

	/**
	 * 获取估算大小，可能包含尚未清理的过期条目。
	 *
	 * @return 估算条目数
	 */
	public long estimatedSize() {
		return cache.estimatedSize();
	}

	/** 执行待处理的过期清理和容量淘汰。 */
	public void cleanUp() {
		cache.cleanUp();
	}

	/**
	 * 获取统计快照。加载次数仅统计实际执行的加载函数，正常返回空值也算成功。
	 *
	 * @return 不可变的统计快照
	 */
	public Stats stats() {
		CacheStats stats = cache.stats();
		return new Stats(stats.hitCount(), stats.missCount(), loadSuccesses.get(), loadFailures.get(),
			stats.evictionCount(), stats.hitRate(), estimatedSize(), maxSize);
	}

	/**
	 * 本地缓存的统计快照。
	 *
	 * @param hitCount 命中次数，含命中空结果
	 * @param missCount 未命中次数
	 * @param loadSuccessCount 正常返回的加载次数
	 * @param loadFailureCount 抛出异常的加载次数
	 * @param evictionCount 自动淘汰次数
	 * @param hitRate 命中率，无请求时为 1
	 * @param estimatedSize 估算条目数
	 * @param maxSize 最大条目数
	 */
	public record Stats(long hitCount, long missCount, long loadSuccessCount, long loadFailureCount,
						long evictionCount, double hitRate, long estimatedSize, long maxSize) {
	}

	/**
	 * 本地缓存构建器。默认使用系统单调时钟、异步维护且不缓存空结果。
	 *
	 * @param <K> 键类型上界
	 * @param <V> 值类型上界
	 */
	public static final class Builder<K, V> {

		private long maxSize;
		private long ttlNanos;
		private boolean cacheNullValues;
		private long negativeTtlNanos;
		private LongSupplier nanoClock = System::nanoTime;
		private boolean synchronousMaintenance;

		private Builder() {
		}

		/**
		 * 设置容量。
		 *
		 * @param maxSize 最大条目数，必须为正
		 * @return 当前构建器
		 */
		public Builder<K, V> maxSize(long maxSize) {
			if (maxSize <= 0) {
				throw new IllegalArgumentException("maxSize must be positive");
			}
			this.maxSize = maxSize;
			return this;
		}

		/**
		 * 设置从写入开始计算的有效期。
		 *
		 * @param ttl 有效期，必须为正
		 * @return 当前构建器
		 */
		public Builder<K, V> ttl(Duration ttl) {
			this.ttlNanos = positiveNanos(ttl, "ttl");
			return this;
		}

		/**
		 * 设置是否缓存空结果。
		 *
		 * @param enabled 为真时缓存空结果
		 * @return 当前构建器
		 */
		public Builder<K, V> cacheNullValues(boolean enabled) {
			this.cacheNullValues = enabled;
			return this;
		}

		/**
		 * 单独设置空结果的有效期，默认沿用普通条目的有效期。
		 *
		 * @param negativeTtl 有效期，必须为正
		 * @return 当前构建器
		 */
		public Builder<K, V> negativeTtl(Duration negativeTtl) {
			this.negativeTtlNanos = positiveNanos(negativeTtl, "negativeTtl");
			return this;
		}

		/**
		 * 指定缓存计时使用的时钟。
		 *
		 * @param nanoClock 以纳秒为单位的单调时钟
		 * @return 当前构建器
		 */
		public Builder<K, V> nanoClock(LongSupplier nanoClock) {
			this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
			return this;
		}

		/**
		 * 指定是否在调用线程执行缓存维护任务。
		 *
		 * @param enabled 为真时同步执行维护任务
		 * @return 当前构建器
		 */
		public Builder<K, V> synchronousMaintenance(boolean enabled) {
			this.synchronousMaintenance = enabled;
			return this;
		}

		/**
		 * 按当前配置创建独立的空缓存。
		 *
		 * @param <K1> 实际键类型
		 * @param <V1> 实际值类型
		 * @return 新缓存
		 * @throws IllegalStateException 未指定容量或有效期
		 */
		public <K1 extends K, V1 extends V> BoundedLocalCache<K1, V1> build() {
			if (maxSize == 0 || ttlNanos == 0) {
				throw new IllegalStateException("maxSize and ttl are required");
			}
			return new BoundedLocalCache<>(this);
		}

		private static long positiveNanos(Duration duration, String name) {
			if (!Objects.requireNonNull(duration, name).isPositive()) {
				throw new IllegalArgumentException(name + " must be positive");
			}
			try {
				return duration.toNanos();
			} catch (ArithmeticException overflow) {
				return Long.MAX_VALUE;
			}
		}
	}
}
