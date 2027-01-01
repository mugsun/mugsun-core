package com.mugsun.core.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedLocalCacheTest {

	private static final Duration TTL = Duration.ofMinutes(1);

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void concurrentRequestsShareOneLoadIncludingNegativeResults(boolean negative) throws Exception {
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(8).ttl(TTL).cacheNullValues(true).build();
		String expected = negative ? null : "v1";
		int threads = 16;
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch loading = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AtomicInteger loads = new AtomicInteger();
		List<Future<String>> calls = new ArrayList<>();
		try (var pool = Executors.newFixedThreadPool(threads)) {
			try {
				for (int i = 0; i < threads; i++) {
					calls.add(pool.submit(() -> {
						ready.countDown();
						return cache.getOrLoad("k", key -> {
							loads.incrementAndGet();
							loading.countDown();
							try {
								assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
							} catch (InterruptedException ex) {
								Thread.currentThread().interrupt();
								throw new AssertionError(ex);
							}
							return expected;
						});
					}));
				}
				assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
				assertThat(loading.await(10, TimeUnit.SECONDS)).isTrue();
				assertThat(calls).noneMatch(Future::isDone);
			} finally {
				finish.countDown();
			}
			for (Future<String> call : calls) {
				assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo(expected);
			}
		}
		assertThat(loads).hasValue(1);
		assertThat(cache.stats().loadSuccessCount()).isOne();
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void absentResultSharedOnlyWhileLoading(boolean fail) throws Exception {
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(8).ttl(TTL).cacheNullValues(false).build();
		int count = 32;
		var workers = new ConcurrentLinkedQueue<Thread>();
		var ready = new CountDownLatch(count);
		var start = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var loads = new AtomicInteger();
		var failure = new IllegalStateException("load");
		Function<String, String> loader = key -> {
			loads.incrementAndGet();
			try {
				assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
			if (fail) {
				throw failure;
			}
			return null;
		};
		List<Future<String>> calls = new ArrayList<>();
		try (var pool = Executors.newFixedThreadPool(count)) {
			try {
				for (int i = 0; i < count; i++) {
					calls.add(pool.submit(() -> {
						ready.countDown();
						start.await();
						workers.add(Thread.currentThread());
						return cache.getOrLoad("missing", loader);
					}));
				}
				assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
				start.countDown();
				// 所有调用都已越过起跑线并进入等待，才准许加载返回。
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
				while (workers.size() != count || workers.stream().anyMatch(t -> t.getState() == Thread.State.RUNNABLE)) {
					assertThat(System.nanoTime() - deadline).isNegative();
					Thread.sleep(1);
				}
				assertThat(loads).hasValue(1);
			} finally {
				start.countDown();
				finish.countDown();
			}
			for (Future<String> call : calls) {
				if (fail) {
					assertThatThrownBy(() -> call.get(5, TimeUnit.SECONDS))
						.isInstanceOf(ExecutionException.class).hasCause(failure);
				} else {
					assertThat(call.get(5, TimeUnit.SECONDS)).isNull();
				}
			}
		}
		assertThat(loads).hasValue(1);
		assertThat(cache.estimatedSize()).isZero();
		assertThat(cache.getOrLoad("missing", key -> {
			loads.incrementAndGet();
			return null;
		})).isNull();
		assertThat(loads).hasValue(2);
	}

	@Test
	void interruptingOneWaiterPreservesItsFlagAndDoesNotCancelTheFlight() throws Exception {
		var cache = BoundedLocalCache.<String, String>of(4, TTL);
		var loading = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var interrupted = new AtomicReference<Thread>();
		var other = new AtomicReference<Thread>();
		Function<String, String> unexpected = key -> { throw new AssertionError("duplicate load"); };
		try (var pool = Executors.newFixedThreadPool(3)) {
			var owner = pool.submit(() -> cache.getOrLoad("k", key -> {
				loading.countDown();
				try {
					assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new AssertionError(ex);
				}
				return null;
			}));
			Future<Boolean> first;
			Future<String> second;
			try {
				assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
				first = pool.submit(() -> {
					interrupted.set(Thread.currentThread());
					assertThat(cache.getOrLoad("k", unexpected)).isNull();
					return Thread.currentThread().isInterrupted();
				});
				second = pool.submit(() -> {
					other.set(Thread.currentThread());
					return cache.getOrLoad("k", unexpected);
				});
				awaitWaiting(interrupted);
				awaitWaiting(other);
				interrupted.get().interrupt();
			} finally {
				finish.countDown();
			}
			assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
			assertThat(second.get(5, TimeUnit.SECONDS)).isNull();
			assertThat(owner.get(5, TimeUnit.SECONDS)).isNull();
		}
		assertThat(cache.stats().loadSuccessCount()).isOne();
		assertThat(cache.stats().loadFailureCount()).isZero();
		assertThat(cache.getOrLoad("k", key -> "retry")).isEqualTo("retry");
	}

	private static void awaitWaiting(AtomicReference<Thread> worker) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (worker.get() == null || worker.get().getState() != Thread.State.WAITING) {
			assertThat(System.nanoTime() - deadline).isNegative();
			Thread.sleep(1);
		}
	}

	@Test
	void recursiveLoadFailsInsteadOfWaitingForItself() {
		var cache = BoundedLocalCache.<String, String>of(2, TTL);
		assertThatIllegalStateException().isThrownBy(() ->
			cache.getOrLoad("k", key -> cache.getOrLoad(key, ignored -> "inner")));
		assertThat(cache.stats().loadFailureCount()).isOne();
		assertThat(cache.getOrLoad("k", key -> "retry")).isEqualTo("retry");
	}

	@Test
	void failedLoadCanBeRetriedAndIsCountedOnce() {
		BoundedLocalCache<String, String> cache = BoundedLocalCache.of(2, TTL);
		IllegalStateException failure = new IllegalStateException("load");
		assertThatThrownBy(() -> cache.getOrLoad("k", k -> { throw failure; })).isSameAs(failure);
		assertThat(cache.estimatedSize()).isZero();
		assertThat(cache.getOrLoad("k", k -> "v1")).isEqualTo("v1");
		assertThat(cache.stats().loadFailureCount()).isOne();
		assertThat(cache.stats().loadSuccessCount()).isOne();
	}

	@Test
	void enforcesCapacityAndCountsEvictions() {
		var cache = BoundedLocalCache.<Integer, Integer>builder().maxSize(4).ttl(TTL)
			.synchronousMaintenance(true).build();
		for (int i = 0; i < 100; i++) {
			cache.put(i, i);
		}
		cache.cleanUp();
		assertThat(cache.estimatedSize()).isBetween(1L, 4L);
		assertThat(cache.stats().evictionCount()).isPositive();
	}

	@Test
	void readsDoNotExtendEitherLifetimeAndReplacementsResetIt() {
		AtomicLong clock = new AtomicLong();
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(8).ttl(Duration.ofNanos(10)).cacheNullValues(true)
			.negativeTtl(Duration.ofNanos(3)).nanoClock(clock::get)
			.synchronousMaintenance(true).build();
		cache.put("p", "v1");
		assertThat(cache.getOrLoad("n", k -> null)).isNull();
		clock.set(2);
		assertThat(cache.getOrLoad("n", k -> "early")).isNull();
		clock.set(3);
		assertThat(cache.getOrLoad("n", k -> "v2")).isEqualTo("v2");
		clock.set(9);
		assertThat(cache.getIfPresent("p")).contains("v1");
		clock.set(10);
		assertThat(cache.getIfPresent("p")).isEmpty();
		assertThat(cache.getIfPresent("n")).contains("v2");
		cache.putNegative("n");
		clock.set(11);
		cache.put("n", "v3");
		clock.set(20);
		assertThat(cache.getIfPresent("n")).contains("v3");
		clock.set(21);
		assertThat(cache.getIfPresent("n")).isEmpty();
	}

	@Test
	void replacingPositiveWithNegativeUsesShortTtlAndOnlyCountsRealLoads() {
		AtomicLong clock = new AtomicLong();
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(4).ttl(TTL).cacheNullValues(true).negativeTtl(Duration.ofSeconds(2))
			.nanoClock(clock::get).synchronousMaintenance(true).build();
		cache.put("k", "v1");
		clock.set(Duration.ofSeconds(1).toNanos());
		cache.putNegative("k");
		clock.set(Duration.ofSeconds(3).toNanos() - 1);
		assertThat(cache.getIfPresent("k")).isEmpty();
		assertThat(cache.getOrLoad("k", k -> "early")).isNull();
		assertThat(cache.stats().loadSuccessCount()).isZero();
		clock.incrementAndGet();
		assertThat(cache.getOrLoad("k", k -> "v2")).isEqualTo("v2");
		var stats = cache.stats();
		assertThat(stats.hitCount()).isEqualTo(2);
		assertThat(stats.missCount()).isOne();
		assertThat(stats.loadSuccessCount()).isOne();
		assertThat(stats.loadFailureCount()).isZero();
	}

	@Test
	void negativeEntriesInheritTtlAndCanBeInvalidated() {
		AtomicLong clock = new AtomicLong();
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(8).ttl(TTL).nanoClock(clock::get).cacheNullValues(true).build();
		cache.put("a", "v1");
		cache.putNegative("b");
		cache.put("c", null);
		clock.set(TTL.toNanos() - 1);
		assertThat(cache.getOrLoad("c", k -> "early")).isNull();
		cache.invalidate("a");
		cache.invalidate("b");
		assertThat(cache.getIfPresent("a")).isEmpty();
		assertThat(cache.getOrLoad("b", k -> "v2")).isEqualTo("v2");
		clock.incrementAndGet();
		assertThat(cache.getOrLoad("c", k -> "v3")).isEqualTo("v3");
		cache.putNegative("a");
		cache.invalidateAll();
		assertThat(cache.getIfPresent("b")).isEmpty();
		assertThat(cache.getOrLoad("a", k -> "v4")).isEqualTo("v4");
	}

	@Test
	void nullsAreNotCachedByDefault() {
		BoundedLocalCache<String, String> cache = BoundedLocalCache.of(4, TTL);
		cache.put("k", "v1");
		cache.putNegative("k");
		assertThat(cache.getOrLoad("k", k -> null)).isNull();
		assertThat(cache.estimatedSize()).isZero();
		assertThat(cache.getOrLoad("k", k -> "v2")).isEqualTo("v2");
		assertThat(cache.stats().loadSuccessCount()).isEqualTo(2);
		assertThat(cache.stats().loadFailureCount()).isZero();
	}

	@Test
	void statsAreSnapshotsAndNegativeHitsCountAsHits() {
		BoundedLocalCache<String, String> cache = BoundedLocalCache.builder()
			.maxSize(8).ttl(TTL).cacheNullValues(true).synchronousMaintenance(true).build();
		assertThat(cache.stats().hitRate()).isEqualTo(1.0);
		cache.getOrLoad("a", k -> "v1");
		cache.getOrLoad("b", k -> null);
		assertThat(cache.getIfPresent("b")).isEmpty();
		assertThat(cache.getOrLoad("a", k -> "other")).isEqualTo("v1");
		var stats = cache.stats();
		cache.invalidateAll();
		cache.getIfPresent("a");
		assertThat(stats).isEqualTo(new BoundedLocalCache.Stats(2, 2, 2, 0, 0, 0.5, 2, 8));
		assertThat(cache.stats().missCount()).isEqualTo(3);
		assertThat(cache.stats().evictionCount()).isZero();
	}

	@Test
	void nullKeysAreRejectedBeforeAnyLookupOrMutation() {
		for (boolean negatives : new boolean[] {false, true}) {
			var cache = BoundedLocalCache.builder().maxSize(4).ttl(TTL).cacheNullValues(negatives).build();
			var before = cache.stats();
			assertThatNullPointerException().isThrownBy(() -> cache.getOrLoad(null, k -> "v1")).withMessage("key");
			assertThatNullPointerException().isThrownBy(() -> cache.getIfPresent(null)).withMessage("key");
			assertThatNullPointerException().isThrownBy(() -> cache.put(null, "v1")).withMessage("key");
			assertThatNullPointerException().isThrownBy(() -> cache.put(null, null)).withMessage("key");
			assertThatNullPointerException().isThrownBy(() -> cache.putNegative(null)).withMessage("key");
			assertThatNullPointerException().isThrownBy(() -> cache.invalidate(null)).withMessage("key");
			assertThat(cache.stats()).isEqualTo(before);
		}
	}

	@Test
	void rejectsIncompleteOrInvalidConfigurationAndNullInputs() {
		assertThatIllegalStateException().isThrownBy(() -> BoundedLocalCache.builder().ttl(TTL).build());
		assertThatIllegalStateException().isThrownBy(() -> BoundedLocalCache.builder().maxSize(1).build());
		assertThatIllegalArgumentException().isThrownBy(() -> BoundedLocalCache.of(0, TTL));
		assertThatIllegalArgumentException().isThrownBy(() -> BoundedLocalCache.of(-1, TTL));
		assertThatIllegalArgumentException().isThrownBy(() -> BoundedLocalCache.of(1, Duration.ZERO));
		assertThatIllegalArgumentException().isThrownBy(() -> BoundedLocalCache.builder().negativeTtl(TTL.negated()));
		assertThatNullPointerException().isThrownBy(() -> BoundedLocalCache.of(1, null));
		assertThatNullPointerException().isThrownBy(() -> BoundedLocalCache.builder().nanoClock(null));
		var cache = BoundedLocalCache.of(1, TTL);
		assertThatNullPointerException().isThrownBy(() -> cache.getOrLoad("k", null));
	}
}
