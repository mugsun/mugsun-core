package com.mugsun.core.lock.template;

import com.mugsun.core.lock.client.LockClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** 定时线程只推进租期状态。客户端 I/O 和用户回调均不占用定时线程。 */
final class LockWatchdog {

	private static final Logger log = LoggerFactory.getLogger(LockWatchdog.class);
	private static final long MAX_ATTEMPT = TimeUnit.SECONDS.toNanos(5);
	private static final long MIN_RETRY = TimeUnit.MILLISECONDS.toNanos(1);
	private static final long MAX_RETRY = TimeUnit.MILLISECONDS.toNanos(100);

	private final LockClient client;
	private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
		Thread.ofPlatform().daemon().name("mugsun-lock-timer").inheritInheritableThreadLocals(false).factory());
	private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
		Thread.ofVirtual().name("mugsun-lock-renew-", 0).inheritInheritableThreadLocals(false).factory());
	private final ExecutorService notifications = Executors.newThreadPerTaskExecutor(
		Thread.ofVirtual().name("mugsun-lock-loss-", 0).inheritInheritableThreadLocals(false).factory());
	private final Semaphore slots = new Semaphore(256);
	private final LongAdder successes = new LongAdder();
	private final LongAdder failures = new LongAdder();
	private final LongAdder losses = new LongAdder();
	private final LongAccumulator maxLag = new LongAccumulator(Long::max, 0);

	LockWatchdog(LockClient client) {
		this.client = client;
		timer.setRemoveOnCancelPolicy(true);
	}

	LockTemplate.RenewalStats stats() {
		return new LockTemplate.RenewalStats(successes.sum(), failures.sum(), losses.sum(), maxLag.get());
	}

	void shutdown() {
		timer.shutdownNow();
		workers.shutdownNow();
		notifications.shutdownNow();
		// 不让忽略中断的外部客户端或用户代码无限阻塞容器关闭。
		long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		try {
			for (ExecutorService executor : List.of(timer, workers, notifications)) {
				if (!executor.awaitTermination(Math.max(0, limit - System.nanoTime()), NANOSECONDS)) {
					log.warn("锁续期或通知任务未在关闭期限内退出，请检查客户端超时和回调中断处理");
				}
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private void notifyAsync(Runnable task) {
		try {
			notifications.execute(task);
		} catch (RejectedExecutionException ex) {
			if (!notifications.isShutdown()) {
				throw ex;
			}
		}
	}

	/** 每次成功加锁独享一个租期状态。仅在短临界区内切换定时任务，绝不持监视器调用客户端。 */
	final class Lease {
		private final String key;
		private final String token;
		private final Duration ttl;
		private final long ttlNanos;
		private long deadline;
		private boolean stopped;
		private boolean lost;
		private ScheduledFuture<?> task;
		private Attempt renewing;
		private Map<LockHandle, Runnable> listeners;

		Lease(String key, String token, Duration ttl, long ttlNanos, long start) {
			this.key = key;
			this.token = token;
			this.ttl = ttl;
			this.ttlNanos = ttlNanos;
			this.deadline = start + ttlNanos;
		}

		synchronized boolean valid(long now) {
			return !stopped && !lost && deadline - now > 0;
		}

		synchronized void start(boolean autoRenew) {
			if (timer.isShutdown()) {
				if (autoRenew) {
					throw new IllegalStateException("应用正在关闭，不能再加需要自动续期的锁");
				}
				return;
			}
			if (autoRenew) {
				schedule(false);
			} else {
				task = timer.schedule(this::expire, deadline - System.nanoTime(), NANOSECONDS);
			}
		}

		private void schedule(boolean retry) {
			long now = System.nanoTime();
			long remaining = deadline - now;
			if (remaining <= 0) {
				lose();
				return;
			}
			long delay = retry
				? Math.min(remaining, Math.clamp(remaining / 8, MIN_RETRY, MAX_RETRY))
				: remaining / 3;
			task = timer.schedule(() -> dispatch(now + delay), delay, NANOSECONDS);
		}

		private synchronized void dispatch(long due) {
			if (stopped || lost || renewing != null) {
				return;
			}
			long now = System.nanoTime();
			long remaining = deadline - now;
			maxLag.accumulate(now - due);
			if (remaining <= 0) {
				lose();
				return;
			}
			// 不在定时线程排队等待容量。短暂饱和时让出线程，按剩余租期重试。
			if (!slots.tryAcquire()) {
				schedule(true);
				return;
			}
			long budget = Math.min(MAX_ATTEMPT, remaining / 2);
			Attempt attempt = new Attempt(due, now + budget);
			renewing = attempt;
			try {
				task = timer.schedule(attempt::timeout, budget, NANOSECONDS);
				workers.execute(attempt);
			} catch (RejectedExecutionException ex) {
				slots.release();
				renewing = null;
				task.cancel(false);
				if (!timer.isShutdown()) {
					failures.increment();
					schedule(true);
				}
			}
		}

		// 超时只中断，不提前释放并发许可或清除 renewing。忽略中断的客户端也不会产生重叠调用。
		private final class Attempt implements Runnable {
			private final long due;
			private final long limit;
			private Thread runner;
			private boolean timedOut;

			Attempt(long due, long limit) {
				this.due = due;
				this.limit = limit;
			}

			@Override
			public void run() {
				long start = System.nanoTime();
				Boolean renewed = null;
				try {
					synchronized (Lease.this) {
						start = System.nanoTime();
						maxLag.accumulate(start - due);
						if (stopped || lost || timedOut || limit - start <= 0) {
							return;
						}
						runner = Thread.currentThread();
					}
					renewed = client.renew(key, token, ttl);
				} catch (RuntimeException ex) {
					log.warn("锁 {} 续期出错，将在剩余租期内重试：{}", key, ex.toString());
				} finally {
					slots.release();
					finish(this, start, renewed);
				}
			}

			void timeout() {
				synchronized (Lease.this) {
					if (stopped || lost || renewing != this) {
						return;
					}
					timedOut = true;
					failures.increment();
					task = timer.schedule(Lease.this::expire, deadline - System.nanoTime(), NANOSECONDS);
					if (runner != null) {
						runner.interrupt();
					}
				}
			}
		}

		private synchronized void finish(Attempt attempt, long start, Boolean renewed) {
			if (stopped || lost || renewing != attempt || timer.isShutdown()) {
				return;
			}
			renewing = null;
			task.cancel(false);
			long now = System.nanoTime();
			boolean late = attempt.timedOut || attempt.limit - now <= 0;
			if (late || !Boolean.TRUE.equals(renewed)) {
				if (!attempt.timedOut) {
					failures.increment();
				}
				if (!late && Boolean.FALSE.equals(renewed)) {
					lose();
				} else {
					schedule(true);
				}
				return;
			}
			successes.increment();
			deadline = start + ttlNanos;
			schedule(false);
		}

		private synchronized void expire() {
			if (!stopped && !lost && deadline - System.nanoTime() <= 0) {
				lose();
			}
		}

		synchronized void stop() {
			expire();
			stopped = true;
			if (task != null) {
				task.cancel(false);
			}
			if (renewing != null && renewing.runner != null) {
				renewing.runner.interrupt();
			}
		}

		synchronized void onLoss(LockHandle handle, Runnable callback) {
			if (lost) {
				notifyListener(callback);
			} else if (!stopped) {
				if (listeners == null) {
					listeners = new IdentityHashMap<>();
				}
				listeners.put(handle, callback);
			}
		}

		synchronized void detach(LockHandle handle) {
			if (listeners != null) {
				listeners.remove(handle);
			}
		}

		synchronized void lose() {
			if (lost) {
				return;
			}
			lost = true;
			losses.increment();
			notifyAsync(() -> log.warn("锁 {} 已失效，其他调用可能进入临界区", key));
			if (listeners != null) {
				listeners.values().forEach(this::notifyListener);
				listeners = null;
			}
		}

		private void notifyListener(Runnable callback) {
			notifyAsync(() -> {
				try {
					callback.run();
				} catch (RuntimeException ex) {
					log.warn("锁 {} 丢锁回调执行失败", key, ex);
				}
			});
		}
	}
}
