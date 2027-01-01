package com.mugsun.core.tx.outbox;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.SmartLifecycle;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 本地消息表中继器：周期性从 {@link OutboxStore} 认领待投递事件并交给 {@link OutboxPublisher} 发布；
 * 支持指数退避重试、超限转入 {@link OutboxStatus#DEAD} 与僵尸锁回收。
 */
public class OutboxRelay implements SmartLifecycle, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
	private static final int MAX_ERROR_BYTES = 256;
	private static final Pattern JWT_PATTERN =
		Pattern.compile("eyJ[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
	private static final Pattern AUTH_SCHEME_PATTERN =
		Pattern.compile("(?i)(Bearer\\s+|Basic\\s+)[A-Za-z0-9._~+/=-]+");
	private static final Pattern SECRET_KV_PATTERN =
		Pattern.compile("(?i)((?:password|passwd|secret|accessToken|api[_-]?key|authorization|token)\\s*[=:]\\s*)[^\\s&,;}\"']+");
	private static final Pattern MOBILE_PATTERN =
		Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
	private static final Pattern EMAIL_PATTERN =
		Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

	private final OutboxStore store;
	private final OutboxPublisher publisher;
	private final String workerId;
	private final int batchSize;
	private final int maxRetries;
	private final int maxLeaseRecoveries;
	private final long baseBackoffMs;
	private final long pollIntervalMs;
	private final long lockTimeoutMs;
	private final Supplier<Instant> time;
	private final LongAdder ackFailures = new LongAdder();
	private final AtomicBoolean draining = new AtomicBoolean(false);
	private volatile RelayScheduler scheduler;

	// 每次启动独立持有唤醒标记，旧任务或迟到的拒绝通知不能清除新调度器的标记。
	private record RelayScheduler(ScheduledExecutorService executor, AtomicBoolean wakePending) {}

	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, int batchSize, int maxRetries,
					   long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs) {
		this(store, publisher, batchSize, maxRetries, OutboxProperties.DEFAULT_MAX_LEASE_RECOVERIES,
			baseBackoffMs, pollIntervalMs, lockTimeoutMs);
	}

	/** JDBC 存储默认以数据库时间判断租期、到期时间和回收时间。 */
	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, int batchSize, int maxRetries,
					   int maxLeaseRecoveries, long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs) {
		this(store, publisher, null, batchSize, maxRetries, maxLeaseRecoveries, baseBackoffMs, pollIntervalMs,
			lockTimeoutMs, defaultTime(store));
	}

	private static Supplier<Instant> defaultTime(OutboxStore store) {
		if (store instanceof JdbcOutboxStore jdbc) {
			return jdbc::databaseNow;
		}
		return Instant::now;
	}

	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, String workerId, int batchSize, int maxRetries,
					   long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs, Clock clock) {
		this(store, publisher, workerId, batchSize, maxRetries, OutboxProperties.DEFAULT_MAX_LEASE_RECOVERIES,
			baseBackoffMs, pollIntervalMs, lockTimeoutMs, clock);
	}

	/** 显式指定时钟，便于控制租期和重试时间。 */
	public OutboxRelay(OutboxStore store, OutboxPublisher publisher, String workerId, int batchSize, int maxRetries,
					   int maxLeaseRecoveries, long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs, Clock clock) {
		this(store, publisher, workerId, batchSize, maxRetries, maxLeaseRecoveries, baseBackoffMs, pollIntervalMs,
			lockTimeoutMs, Objects.requireNonNull(clock, "clock must not be null")::instant);
	}

	private OutboxRelay(OutboxStore store, OutboxPublisher publisher, String workerId, int batchSize, int maxRetries,
						int maxLeaseRecoveries, long baseBackoffMs, long pollIntervalMs, long lockTimeoutMs,
						Supplier<Instant> time) {
		this.store = Objects.requireNonNull(store, "store must not be null");
		this.publisher = Objects.requireNonNull(publisher, "publisher must not be null");
		this.workerId = workerId == null || workerId.isBlank()
			? "relay-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10)
			: workerId;
		this.batchSize = Math.clamp(batchSize, 1, OutboxProperties.MAX_BATCH_SIZE);
		this.maxLeaseRecoveries = Math.max(1, maxLeaseRecoveries);
		this.maxRetries = Math.max(0, maxRetries);
		this.baseBackoffMs = Math.max(50L, baseBackoffMs);
		this.pollIntervalMs = Math.max(50L, pollIntervalMs);
		this.lockTimeoutMs = Math.max(1000L, lockTimeoutMs);
		this.time = time;
	}

	/** 立即执行一轮认领与投递，返回本轮成功投递的事件条数 */
	public int pollOnce() {
		if (!draining.compareAndSet(false, true)) {
			return 0;
		}
		try {
			Instant now = time.get();
			store.resetStaleProcessing(now.minusMillis(lockTimeoutMs), now, maxRetries, maxLeaseRecoveries);
			// 只认领下一条即将发布的事件。发布阻塞时，其余事件仍为 PENDING，不消耗租约回收次数。
			Instant loopDeadline = time.get().plusMillis(lockTimeoutMs);
			int sent = 0;
			for (int index = 0; index < batchSize; index++) {
				Instant claimedAt = time.get();
				if (!claimedAt.isBefore(loopDeadline)) {
					break;
				}
				String token = UUID.randomUUID().toString();
				var claimed = store.claimBatch(workerId, 1, claimedAt, token);
				if (claimed.isEmpty()) {
					break;
				}
				OutboxEvent event = claimed.getFirst();
				// 单轮预算只限制新认领，已认领行享有从自身认领时间起算的完整租期。
				Instant rowExpires = claimedAt.plusMillis(lockTimeoutMs);
				Instant checkAt = time.get();
				boolean owned = checkAt.isBefore(rowExpires)
					&& store.isClaimedBy(event.id(), workerId, token, checkAt.minusMillis(lockTimeoutMs));
				// 归属检查本身也可能用尽租期。
				Instant checked = time.get();
				if (!checkAt.isBefore(rowExpires) || !checked.isBefore(rowExpires)) {
					releaseUnpublished(event.id(), token, checked);
					break;
				}
				if (!owned) {
					log.warn("Outbox 事件认领已丢失，跳过发布 id={} worker={}", event.id(), workerId);
					continue;
				}
				if (event.retryCount() > maxRetries) {
					if (!store.tryMarkDead(event.id(), workerId, token, event.retryCount(), "delivery retries exhausted")) {
						log.warn("Outbox 事件转 DEAD 时认领已丢失 id={} worker={}", event.id(), workerId);
					}
					continue;
				}
				try {
					String tenant = event.tenantId().isBlank() ? null : event.tenantId();
					TenantContextHolder.run(tenant, () -> publisher.publish(event));
				} catch (RuntimeException ex) {
					recordPublishFailure(event, token, ex);
					continue;
				}
				if (acknowledge(event, token)) {
					sent++;
				}
			}
			return sent;
		} finally {
			draining.set(false);
		}
	}

	private void releaseUnpublished(String id, String token, Instant now) {
		try {
			store.releaseClaim(id, workerId, token, now);
		} catch (RuntimeException ex) {
			log.warn("Outbox 归还未发布的认领失败，等待租约回收 id={} worker={}", id, workerId, ex);
		}
	}

	private void recordPublishFailure(OutboxEvent event, String token, RuntimeException ex) {
		int nextRetry = event.retryCount() == Integer.MAX_VALUE ? Integer.MAX_VALUE : event.retryCount() + 1;
		String error = formatLastError(ex);
		if (event.retryCount() >= maxRetries) {
			if (store.tryMarkDead(event.id(), workerId, token, nextRetry, error)) {
				log.error("Outbox 事件重试耗尽已转入 DEAD id={} topic={} retries={} error={}",
					event.id(), event.topic(), nextRetry, error, ex);
			} else {
				log.warn("Outbox 事件标记 DEAD 时认领已丢失 id={} worker={}", event.id(), workerId);
			}
		} else {
			long backoff = computeBackoffMs(nextRetry);
			if (store.tryMarkRetry(event.id(), workerId, token, nextRetry, time.get().plusMillis(backoff), error)) {
				log.warn("Outbox 事件投递失败，将在 {}ms 后第 {} 次重试 id={} topic={} err={}",
					backoff, nextRetry, event.id(), event.topic(), error, ex);
			} else {
				log.warn("Outbox 事件标记 RETRY 时认领已丢失 id={} worker={}", event.id(), workerId);
			}
		}
	}

	private boolean acknowledge(OutboxEvent event, String token) {
		for (int attempt = 1; attempt <= 3; attempt++) {
			try {
				if (store.tryMarkSent(event.id(), workerId, token, time.get())) {
					return true;
				}
				// CAS 未命中表示所有权已丢失，重复确认不能修复。
				ackFailures.increment();
				log.error("Outbox 事件已发布，确认时认领已丢失 id={} worker={}", event.id(), workerId);
				return false;
			} catch (RuntimeException ex) {
				if (attempt == 3) {
					ackFailures.increment();
					log.error("Outbox 事件已发布，三次确认均失败，等待租约回收 id={} worker={}", event.id(), workerId, ex);
				}
			}
		}
		return false;
	}

	/** 已发布但最终未能写入 SENT 的事件数，每条事件每轮至多计一次。 */
	public long ackFailureCount() {
		return ackFailures.sum();
	}

	/** 合并提交后的唤醒任务，执行中允许再排队一次。 */
	public void triggerAsync() {
		RelayScheduler current = scheduler;
		if (current == null || !current.wakePending().compareAndSet(false, true)) {
			return;
		}
		try {
			current.executor().execute(() -> {
				current.wakePending().set(false);
				if (scheduler != current) {
					return;
				}
				try {
					pollOnce();
				} catch (RuntimeException ex) {
					log.warn("Outbox 事务提交后即时投递异常", ex);
				}
			});
		} catch (RejectedExecutionException shutdown) {
			current.wakePending().set(false);
			log.debug("Outbox 中继器已停止，忽略提交后唤醒");
		}
	}

	/**
	 * 构造结构化脱敏诊断摘要（落库 {@code last_error} 用，限制 256 字节）：
	 * 保留根因异常类、业务错误码（{@link ServiceException}）、MDC {@code traceId} 与脱敏后的精简原因，
	 * 兼顾生产可排障与敏感信息保护；完整异常堆栈保留在应用日志中。
	 */
	static String formatLastError(Throwable ex) {
		Throwable root = rootCauseOf(ex);
		Integer errorCode = findErrorCode(ex);
		String traceId = MDC.get("traceId");
		StringBuilder header = new StringBuilder();
		if (root == ex) {
			header.append(ex.getClass().getName());
		} else {
			header.append(ex.getClass().getSimpleName()).append('/').append(root.getClass().getName());
		}
		if (errorCode != null || (traceId != null && !traceId.isBlank())) {
			header.append(" [");
			boolean needSpace = false;
			if (errorCode != null) {
				header.append("code=").append(errorCode);
				needSpace = true;
			}
			if (traceId != null && !traceId.isBlank()) {
				if (needSpace) {
					header.append(' ');
				}
				header.append("trace=").append(traceId.trim());
			}
			header.append(']');
		}
		String rawMsg = root.getMessage();
		if (rawMsg == null || rawMsg.isBlank()) {
			rawMsg = ex.getMessage();
		}
		String sanitized = sanitizeMessage(rawMsg);
		String full = sanitized.isEmpty() ? header.toString() : header + ": " + sanitized;
		return truncateUtf8(full, MAX_ERROR_BYTES);
	}

	private static Throwable rootCauseOf(Throwable ex) {
		Throwable curr = ex;
		for (int depth = 0; depth < 16 && curr.getCause() != null && curr.getCause() != curr; depth++) {
			curr = curr.getCause();
		}
		return curr;
	}

	private static Integer findErrorCode(Throwable ex) {
		Throwable curr = ex;
		for (int depth = 0; depth < 16 && curr != null; depth++) {
			if (curr instanceof ServiceException se && se.getResultCode() != null) {
				return se.getResultCode().getCode();
			}
			if (curr.getCause() == curr) {
				break;
			}
			curr = curr.getCause();
		}
		return null;
	}

	private static String sanitizeMessage(String message) {
		if (message == null || message.isBlank()) {
			return "";
		}
		String s = message.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
		s = JWT_PATTERN.matcher(s).replaceAll("***");
		s = AUTH_SCHEME_PATTERN.matcher(s).replaceAll("$1***");
		s = SECRET_KV_PATTERN.matcher(s).replaceAll("$1***");
		s = MOBILE_PATTERN.matcher(s).replaceAll("1***");
		s = EMAIL_PATTERN.matcher(s).replaceAll("***@***");
		return s;
	}

	private static String truncateUtf8(String value, int maxBytes) {
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		if (bytes.length <= maxBytes) {
			return value;
		}
		int len = 0;
		StringBuilder sb = new StringBuilder(maxBytes);
		for (int i = 0; i < value.length(); ) {
			int cp = value.codePointAt(i);
			int charCount = Character.charCount(cp);
			int cpBytes = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
			if (len + cpBytes > maxBytes) {
				break;
			}
			sb.appendCodePoint(cp);
			len += cpBytes;
			i += charCount;
		}
		return sb.toString();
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
	public synchronized void start() {
		if (scheduler != null) {
			return;
		}
		RelayScheduler next = new RelayScheduler(createScheduler(), new AtomicBoolean());
		try {
			next.executor().scheduleWithFixedDelay(() -> {
				if (scheduler != next) {
					return;
				}
				try {
					pollOnce();
				} catch (RuntimeException ex) {
					log.warn("Outbox 定时轮询异常", ex);
				}
			}, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
			scheduler = next;
		} catch (RuntimeException failure) {
			next.executor().shutdownNow();
			throw failure;
		}
	}

	ScheduledExecutorService createScheduler() {
		return Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(r, "mugsun-outbox-" + workerId);
			thread.setDaemon(true);
			return thread;
		});
	}

	@Override
	public synchronized void stop() {
		RelayScheduler previous = scheduler;
		scheduler = null;
		if (previous != null) {
			previous.executor().shutdownNow();
			try {
				previous.executor().awaitTermination(2, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public boolean isRunning() {
		return scheduler != null;
	}

	@Override
	public void close() {
		stop();
	}
}
