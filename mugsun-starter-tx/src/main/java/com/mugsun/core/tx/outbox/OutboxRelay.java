package com.mugsun.core.tx.outbox;

import com.mugsun.core.tool.context.TenantContextHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本地消息表中继器：周期性从 {@link OutboxStore} 认领待投递事件并交给 {@link OutboxPublisher} 发布；
 * 支持指数退避重试、超限转入 {@link OutboxStatus#DEAD} 与僵尸锁回收。
 */
public class OutboxRelay implements SmartLifecycle, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

	private final OutboxStore store;
	private final OutboxPublisher publisher;
	private final String workerId;
	private final int batchSize;
	private final int maxRetries;
	private final long baseBackoffMs;
	private final long pollIntervalMs;
	private final long lockTimeoutMs;
	private final Clock clock;

	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean draining = new AtomicBoolean(false);
	private ScheduledExecutorService scheduler;

	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, int batchSize, int maxRetries,
					   long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs) {
		this(store, publisher, "relay-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
			batchSize, maxRetries, baseBackoffMs, pollIntervalMs, lockTimeoutMs, Clock.systemUTC());
	}

	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, String workerId, int batchSize, int maxRetries,
					   long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs, Clock clock) {
		this.store = Objects.requireNonNull(store, "store must not be null");
		this.publisher = Objects.requireNonNull(publisher, "publisher must not be null");
		this.workerId = workerId == null || workerId.isBlank()
			? "relay-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10)
			: workerId;
		this.batchSize = Math.max(1, batchSize);
		this.maxRetries = Math.max(0, maxRetries);
		this.baseBackoffMs = Math.max(50L, baseBackoffMs);
		this.pollIntervalMs = Math.max(50L, pollIntervalMs);
		this.lockTimeoutMs = Math.max(1000L, lockTimeoutMs);
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
	}

	/** 立即执行一轮认领与投递，返回本轮成功投递的事件条数 */
	public int pollOnce() {
		if (!draining.compareAndSet(false, true)) {
			return 0;
		}
		try {
			Instant now = clock.instant();
			store.resetStaleProcessing(now.minusMillis(lockTimeoutMs), now, maxRetries);
			List<OutboxEvent> batch = store.claimBatch(workerId, batchSize, now);
			int sent = 0;
			for (OutboxEvent event : batch) {
				if (event.retryCount() > maxRetries) {
					store.markDead(event.id(), workerId, event.retryCount(), "lock timeout retries exhausted");
					log.error("Outbox 事件僵尸锁回收超限已转入 DEAD：id={} topic={} retries={}",
						event.id(), event.topic(), event.retryCount());
					continue;
				}
				try {
					String eventTenant = event.tenantId().isBlank() ? null : event.tenantId();
					TenantContextHolder.run(eventTenant, () -> publisher.publish(event));
					store.markSent(event.id(), workerId, clock.instant());
					sent++;
				} catch (RuntimeException ex) {
					int nextRetry = event.retryCount() + 1;
					String err = ex.getClass().getSimpleName() + ": " + (ex.getMessage() == null ? "" : ex.getMessage());
					if (nextRetry > maxRetries) {
						store.markDead(event.id(), workerId, nextRetry, err);
						log.error("Outbox 事件重试耗尽已转入 DEAD：id={} topic={} retries={}",
							event.id(), event.topic(), nextRetry, ex);
					} else {
						long backoff = computeBackoffMs(nextRetry);
						store.markRetry(event.id(), workerId, nextRetry, clock.instant().plusMillis(backoff), err);
						log.warn("Outbox 事件投递失败，将在 {}ms 后第 {} 次重试：id={} topic={} err={}",
							backoff, nextRetry, event.id(), event.topic(), err);
					}
				}
			}
			return sent;
		} finally {
			draining.set(false);
		}
	}

	/** 事务提交后的轻量异步触发，降低等待下一次定时轮询的延迟 */
	public void triggerAsync() {
		ScheduledExecutorService exec = this.scheduler;
		if (exec != null && running.get() && !exec.isShutdown()) {
			exec.execute(() -> {
				try {
					pollOnce();
				} catch (RuntimeException ex) {
					log.warn("Outbox 事务提交后即时投递异常", ex);
				}
			});
		}
	}

	private long computeBackoffMs(int retryAttempt) {
		int shift = Math.max(0, Math.min(retryAttempt - 1, 10));
		long factor = 1L << shift;
		if (baseBackoffMs >= 300_000L / factor) {
			return 300_000L;
		}
		return baseBackoffMs * factor;
	}

	@Override
	public void start() {
		if (running.compareAndSet(false, true)) {
			this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "mugsun-outbox-" + workerId);
				t.setDaemon(true);
				return t;
			});
			this.scheduler.scheduleWithFixedDelay(() -> {
				try {
					pollOnce();
				} catch (RuntimeException ex) {
					log.warn("Outbox 定时轮询异常", ex);
				}
			}, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
		}
	}

	@Override
	public void stop() {
		if (running.compareAndSet(true, false) && scheduler != null) {
			scheduler.shutdownNow();
			try {
				scheduler.awaitTermination(2, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			scheduler = null;
		}
	}

	@Override
	public boolean isRunning() {
		return running.get();
	}

	@Override
	public void close() {
		stop();
	}
}
