package com.mugsun.core.lock.template;

import com.mugsun.core.lock.client.LockClient;
import com.mugsun.core.lock.exception.LockFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.util.ClassUtils;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 加锁的入口。三种用法：
 *
 * <pre>{@code
 * // 1. 定时任务：多个实例里只让一个执行，别的实例直接跳过
 * lockTemplate.tryRun("job:log-clean", this::clean);
 *
 * // 2. 业务操作：最多等 3 秒，等不到就抛 LockFailedException（前端看到「操作正在进行中，请稍后再试」）
 * lockTemplate.run("order:pay:" + orderId, Duration.ofSeconds(3), () -> pay(orderId));
 * String no = lockTemplate.execute("serial:" + code, Duration.ofSeconds(3), () -> next(code));
 *
 * // 3. 自己拿句柄
 * try (LockHandle held = lockTemplate.tryLock("report:" + id).orElse(null)) {
 *     if (held == null) {
 *         return;
 *     }
 *     build(id);
 * }
 * }</pre>
 *
 * <p><b>租期</b>：不传租期时，锁一直占到释放为止——按默认租期（30 秒）上锁，每过三分之一租期自动续一次，
 * 续期失败可能丢锁，可通过 {@link LockHandle#onLockLost(Runnable)} 接收通知。传了租期就是固定租期：
 * 到时间一定放开，不续期，适合「最多只许占这么久」的场合。
 *
 * <p><b>重入</b>：同一个线程已经拿着某把锁，再抢同一把会直接拿到，不会自己把自己卡住；
 * 租期沿用最外层那一次的，最外层关闭时才真正释放。
 *
 * <p><b>边界</b>：锁挡的是「正常情况下的同时执行」。固定租期到期、Redis 数据丢失、进程长时间停顿时，
 * 仍然可能有第二个进来；不能接受的地方，数据库里要有唯一约束或版本号兜底。
 */
public class LockTemplate implements DisposableBean {

	/** 抢不到就立刻返回，不等 */
	public static final Duration NO_WAIT = Duration.ZERO;

	/** 锁在 Redis 里的统一前缀 */
	public static final String DEFAULT_KEY_PREFIX = "lock:";

	/** 不传租期时的租期：持有期间自动续，进程崩溃后最多这么久放开 */
	public static final Duration DEFAULT_LEASE_TIME = Duration.ofSeconds(30);

	/** 等锁时隔多久再抢一次 */
	public static final Duration DEFAULT_RETRY_INTERVAL = Duration.ofMillis(100);

	/** 没抢到锁时给前端的提示语 */
	public static final String DEFAULT_FAIL_MESSAGE = "操作正在进行中，请稍后再试";

	private static final Logger log = LoggerFactory.getLogger(LockTemplate.class);

	private static final String SPRING_TX_MANAGER = "org.springframework.transaction.support.TransactionSynchronizationManager";

	/** 再长的等待和租期，在本地算时间时也按这个上限算，避免换算成纳秒时溢出 */
	private static final long MAX_NANOS = TimeUnit.DAYS.toNanos(3650);

	private final LockClient client;

	private final String keyPrefix;

	private final Duration leaseTime;

	private final long retryNanos;

	/** 每个模板一个随机编号，加上序号就是持有者令牌：不同进程、同一进程的不同次抢锁都不会重复 */
	private final String instanceId = UUID.randomUUID().toString().replace("-", "");

	private final AtomicLong sequence = new AtomicLong();

	/** 本进程当前拿着的锁。锁是互斥的，所以每个锁名同一时刻最多一条有效记录 */
	private final ConcurrentHashMap<String, Held> holds = new ConcurrentHashMap<>();

	private final LockWatchdog watchdog;

	public LockTemplate(LockClient client) {
		this(client, DEFAULT_KEY_PREFIX, DEFAULT_LEASE_TIME, DEFAULT_RETRY_INTERVAL);
	}

	/**
	 * 创建分布式锁模板。
	 *
	 * @param client        底层锁客户端实现
	 * @param keyPrefix     锁名前面统一加的前缀，可以是空串
	 * @param leaseTime     不传租期时的租期，必须大于 0
	 * @param retryInterval 等锁时隔多久再抢一次，必须大于 0
	 */
	public LockTemplate(LockClient client, String keyPrefix, Duration leaseTime, Duration retryInterval) {
		this.client = Objects.requireNonNull(client, "client");
		this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
		this.leaseTime = requirePositive(leaseTime, "leaseTime");
		this.retryNanos = nanos(requirePositive(retryInterval, "retryInterval"));
		this.watchdog = new LockWatchdog(client);
	}

	/**
	 * 续期与丢锁统计快照，每项自模板创建起累计。
	 *
	 * @param successes 成功续期次数
	 * @param failures 续期异常、超时或所有权不匹配的次数
	 * @param losses 持有期间发现丢锁或到期的次数，每次持锁最多计一次
	 * @param maxLagNanos 从预定续期时刻到实际执行的最大延迟，单位纳秒
	 */
	public record RenewalStats(long successes, long failures, long losses, long maxLagNanos) {
	}

	/** 获取当前模板的续期与丢锁统计快照。 */
	public RenewalStats renewalStats() {
		return watchdog.stats();
	}

	/** 抢锁，不等；拿到以后一直占到关闭为止（自动续期） */
	public Optional<LockHandle> tryLock(String key) {
		return tryLock(key, NO_WAIT, null);
	}

	/** 抢锁，最多等 {@code waitTime}；拿到以后一直占到关闭为止（自动续期） */
	public Optional<LockHandle> tryLock(String key, Duration waitTime) {
		return tryLock(key, waitTime, null);
	}

	/**
	 * 抢锁。
	 *
	 * @param key 锁名，不用带统一前缀
	 * @param waitTime 抢不到时最多等多久；{@code null}、0 或负数都是不等
	 * @param leaseTime 固定租期，到时间一定放开、不续期；{@code null}、0 或负数表示一直占到关闭为止（自动续期）
	 * @return 拿到了返回句柄；没拿到（包括等待时线程被中断）返回空
	 */
	public Optional<LockHandle> tryLock(String key, Duration waitTime, Duration leaseTime) {
		return tryLock(key, waitTime, leaseTime, false);
	}

	/** 立即尝试获取自动续期的锁并分配隔离令牌。 */
	public Optional<LockHandle> tryLockWithFencing(String key) {
		return tryLockWithFencing(key, NO_WAIT);
	}

	/** 最多等待 {@code waitTime} 获取自动续期的锁并分配隔离令牌。 */
	public Optional<LockHandle> tryLockWithFencing(String key, Duration waitTime) {
		return tryLockWithFencing(key, waitTime, null);
	}

	/**
	 * 获取带隔离令牌的锁。只有抢锁成功才请求序号，令牌分配耗时计入首个租期。
	 * 受保护的资源必须自行原子校验并记录已接受的最大序号。重入复用外层令牌。
	 *
	 * @param key 锁名
	 * @param waitTime 最长等待时间
	 * @param leaseTime 固定租期，传入 {@code null} 或非正数时自动续期
	 * @return 成功时返回带正数令牌的句柄，超时则为空
	 * @throws IllegalStateException 试图将已持有的普通锁升级为带令牌的锁
	 * @throws UnsupportedOperationException 底层客户端不支持隔离令牌
	 */
	public Optional<LockHandle> tryLockWithFencing(String key, Duration waitTime, Duration leaseTime) {
		return tryLock(key, waitTime, leaseTime, true);
	}

	/** 立即获取带隔离令牌的自动续期锁，未能取得时抛出 {@link LockFailedException}。 */
	public LockHandle lockWithFencing(String key) {
		return lockWithFencing(key, NO_WAIT);
	}

	/** 获取带隔离令牌的自动续期锁，等待超时抛出 {@link LockFailedException}。 */
	public LockHandle lockWithFencing(String key, Duration waitTime) {
		return lockWithFencing(key, waitTime, null);
	}

	/** 获取带隔离令牌的锁，租期规则同 {@link #tryLockWithFencing(String, Duration, Duration)}。 */
	public LockHandle lockWithFencing(String key, Duration waitTime, Duration leaseTime) {
		return tryLockWithFencing(key, waitTime, leaseTime)
			.orElseThrow(() -> new LockFailedException(key, DEFAULT_FAIL_MESSAGE));
	}

	private Optional<LockHandle> tryLock(String key, Duration waitTime, Duration leaseTime, boolean fencing) {
		if (key == null || key.isBlank()) {
			throw new IllegalArgumentException("锁名不能为空");
		}
		String fullKey = keyPrefix + key;
		Held reentered = reenter(fullKey, fencing);
		if (reentered != null) {
			return Optional.of(new Handle(key, reentered));
		}
		boolean autoRenew = leaseTime == null || leaseTime.isZero() || leaseTime.isNegative();
		Duration ttl = autoRenew ? this.leaseTime : leaseTime;
		long waitNanos = waitTime == null || waitTime.isNegative() ? 0 : nanos(waitTime);
		long deadline = System.nanoTime() + waitNanos;
		while (true) {
			// 有效期从发请求之前算起，本地认为的到期时间只会比 Redis 里的早，不会晚
			long start = System.nanoTime();
			String token = instanceId + ":" + sequence.incrementAndGet();
			if (client.tryAcquire(fullKey, token, ttl)) {
				long remainingLease = start + nanos(ttl) - System.nanoTime();
				if (remainingLease <= 0) {
					releaseAcquired(fullKey, token);
					if (deadline - System.nanoTime() <= 0) {
						return Optional.empty();
					}
					continue;
				}
				long fence = fencing ? allocateFence(fullKey, token) : 0;
				Held held = hold(fullKey, token, ttl, autoRenew, start, fence);
				if (held != null) {
					Handle handle = new Handle(key, held);
					if (handle.isHeld()) {
						return Optional.of(handle);
					}
					handle.close();
				}
				if (deadline - System.nanoTime() <= 0) {
					return Optional.empty();
				}
			}
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0 || !pause(Math.min(remaining, nextRetryNanos()))) {
				return Optional.empty();
			}
		}
	}

	/** 拿到锁再执行并返回结果，执行完释放；最多等 {@code waitTime}，等不到抛 {@link LockFailedException} */
	public <T> T execute(String key, Duration waitTime, Supplier<T> action) {
		return execute(key, waitTime, null, action);
	}

	/** 同 {@link #execute(String, Duration, Supplier)}，租期的含义见 {@link #tryLock(String, Duration, Duration)} */
	public <T> T execute(String key, Duration waitTime, Duration leaseTime, Supplier<T> action) {
		Objects.requireNonNull(action, "action");
		try (LockHandle handle = acquire(key, waitTime, leaseTime)) {
			return action.get();
		}
	}

	private LockHandle acquire(String key, Duration waitTime, Duration leaseTime) {
		LockHandle handle = tryLock(key, waitTime, leaseTime)
			.orElseThrow(() -> new LockFailedException(key, DEFAULT_FAIL_MESSAGE));
		if (!handle.isHeld()) {
			handle.close();
			throw new LockFailedException(key, DEFAULT_FAIL_MESSAGE);
		}
		return handle;
	}

	/**
	 * 拿锁后立即执行业务，延后到当前事务提交或回滚完成时释放。持锁期间自动续期。
	 * 没有可用的事务同步时，业务结束即释放。
	 *
	 * @param <T> 返回值类型
	 * @param key 锁名
	 * @param waitTime 最长等待时间
	 * @param action 持锁执行的业务
	 * @return 业务返回值
	 * @throws LockFailedException 未能取得锁
	 */
	public <T> T executeAfterCommit(String key, Duration waitTime, Supplier<T> action) {
		return executeAfterCommit(key, waitTime, null, action);
	}

	/**
	 * 拿锁后立即执行业务，即使业务抛出异常，也在当前事务完成后释放。
	 * 固定租期应覆盖业务和事务完成所需的总时间。
	 *
	 * @param <T> 返回值类型
	 * @param key 锁名
	 * @param waitTime 最长等待时间
	 * @param leaseTime 固定租期，传入 {@code null} 时自动续期
	 * @param action 持锁执行的业务
	 * @return 业务返回值
	 * @throws LockFailedException 未能取得锁
	 */
	public <T> T executeAfterCommit(String key, Duration waitTime, Duration leaseTime, Supplier<T> action) {
		Objects.requireNonNull(action, "action");
		LockHandle handle = acquire(key, waitTime, leaseTime);
		try {
			return action.get();
		} finally {
			releaseAfterTransaction(handle);
		}
	}

	/**
	 * 拿锁后立即执行任务，自动续期至当前事务完成。没有可用的事务同步时，任务结束即释放。
	 *
	 * @param key 锁名
	 * @param waitTime 最长等待时间
	 * @param action 持锁执行的任务
	 * @throws LockFailedException 未能取得锁
	 */
	public void runAfterCommit(String key, Duration waitTime, Runnable action) {
		runAfterCommit(key, waitTime, null, action);
	}

	/**
	 * 拿锁后立即执行任务，在当前事务提交或回滚完成时释放，固定租期到期后不续期。
	 *
	 * @param key 锁名
	 * @param waitTime 最长等待时间
	 * @param leaseTime 固定租期，传入 {@code null} 时自动续期
	 * @param action 持锁执行的任务
	 * @throws LockFailedException 未能取得锁
	 */
	public void runAfterCommit(String key, Duration waitTime, Duration leaseTime, Runnable action) {
		Objects.requireNonNull(action, "action");
		executeAfterCommit(key, waitTime, leaseTime, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * 当前线程是否存在实际的 Spring 事务。未安装事务支持时返回 {@code false}。
	 *
	 * @return 是否存在实际事务
	 */
	public boolean isTransactionActive() {
		return springTxPresent() && SpringTransactionLockBridge.isTransactionActive();
	}

	/**
	 * 接管句柄并在当前 Spring 事务提交或回滚后关闭。调用方应在 {@code finally} 中调用，
	 * 之后不再自行关闭句柄。缺少事务支持、未启用同步或注册失败时立即关闭。
	 *
	 * @param handle 待释放的锁句柄
	 */
	public void releaseAfterTransaction(LockHandle handle) {
		Objects.requireNonNull(handle, "handle");
		boolean registered = false;
		try {
			if (springTxPresent()) {
				registered = SpringTransactionLockBridge.defer(() -> {
					if (handle instanceof Handle internal) {
						internal.close(true);
					} else {
						handle.close();
					}
				});
			}
		} catch (RuntimeException ex) {
			log.warn("event=lock_release_registration_failed 无法注册事务同步，将立即释放锁", ex);
		} finally {
			if (!registered) {
				handle.close();
			}
		}
	}

	/** 拿到锁再执行，执行完释放；最多等 {@code waitTime}，等不到抛 {@link LockFailedException} */
	public void run(String key, Duration waitTime, Runnable action) {
		run(key, waitTime, null, action);
	}

	/** 同 {@link #run(String, Duration, Runnable)}，租期的含义见 {@link #tryLock(String, Duration, Duration)} */
	public void run(String key, Duration waitTime, Duration leaseTime, Runnable action) {
		Objects.requireNonNull(action, "action");
		execute(key, waitTime, leaseTime, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * 抢得到就执行，抢不到就跳过，不等也不报错。定时任务部署多个实例时用它，每次只有一个实例真正执行。
	 *
	 * @return 执行了返回 true；被别人占着、跳过了返回 false
	 */
	public boolean tryRun(String key, Runnable action) {
		Objects.requireNonNull(action, "action");
		Optional<LockHandle> handle = tryLock(key);
		if (handle.isEmpty()) {
			return false;
		}
		LockHandle held = handle.get();
		if (!held.isHeld()) {
			held.close();
			return false;
		}
		try (held) {
			action.run();
		}
		return true;
	}

	private long allocateFence(String key, String token) {
		try {
			long value = client.nextFencingToken(key);
			if (value <= 0) {
				throw new IllegalStateException("fencing token 必须为正数");
			}
			return value;
		} catch (RuntimeException | Error failure) {
			releaseAcquired(key, token);
			throw failure;
		}
	}

	/** 应用关闭时停掉续期线程。还没释放的锁不在这里强行放：持有它的代码可能还在执行，等它自己关闭或者到期 */
	@Override
	public void destroy() {
		watchdog.shutdown();
	}

	private Held reenter(String fullKey, boolean fencing) {
		Held held = holds.get(fullKey);
		if (held == null || held.owner != Thread.currentThread()) {
			return null;
		}
		synchronized (held) {
			if (!held.heldNow()) {
				return null;
			}
			if (fencing && held.fence == 0) {
				throw new IllegalStateException("请在最外层加锁时启用 fencing token");
			}
			held.count++;
			return held;
		}
	}

	private Held hold(String fullKey, String token, Duration ttl, boolean autoRenew, long startNanos, long fence) {
		var lease = watchdog.new Lease(fullKey, token, ttl, nanos(ttl), startNanos);
		Held held = new Held(fullKey, token, lease, fence);
		if (!held.heldNow()) {
			releaseAcquired(fullKey, token);
			return null;
		}
		// 上一条记录如果还在，只可能是已经失效、持有者还没关闭的：直接盖掉，它关闭时按对象比对，不会删错
		holds.put(fullKey, held);
		try {
			lease.start(autoRenew);
		} catch (RuntimeException | Error e) {
			release(held, false, null);
			throw e;
		}
		return held;
	}

	private void release(Held held, boolean afterCompletion, LockHandle handle) {
		synchronized (held) {
			if (held.released) {
				return;
			}
			if (--held.count > 0) {
				held.lease.detach(handle);
				return;
			}
			held.released = true;
			held.lease.stop();
		}
		holds.remove(held.key, held);
		if (!afterCompletion && isTransactionActive()) {
			log.warn("event=lock_release_in_active_transaction key={} 事务完成前释放最外层锁，其他调用可能提前进入临界区。"
				+ "请在 @Transactional 外获取锁，或使用 executeAfterCommit / releaseAfterTransaction", held.key);
		}
		boolean released;
		try {
			released = client.release(held.key, held.token);
		} catch (RuntimeException e) {
			log.warn("释放锁 {} 出错，它会在租期到了以后自己放开：{}", held.key, e.toString());
			return;
		}
		if (!released) {
			held.lease.lose();
		}
	}

	private void releaseAcquired(String key, String token) {
		try {
			client.release(key, token);
		} catch (RuntimeException e) {
			log.warn("加锁未完成，释放锁 {} 出错：{}", key, e.toString());
		}
	}

	private long nextRetryNanos() {
		// 在间隔的 0.5 到 1.5 倍之间随机，避免一批等待者同时醒来一起抢
		return retryNanos / 2 + ThreadLocalRandom.current().nextLong(retryNanos + 1);
	}

	private static boolean pause(long nanos) {
		try {
			TimeUnit.NANOSECONDS.sleep(nanos);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	// 运行上下文可以屏蔽依赖，实际加载桥接类的加载器也必须能解析它。
	private static boolean springTxPresent() {
		ClassLoader context = ClassUtils.getDefaultClassLoader();
		ClassLoader owner = LockTemplate.class.getClassLoader();
		return ClassUtils.isPresent(SPRING_TX_MANAGER, context)
			&& (context == owner || ClassUtils.isPresent(SPRING_TX_MANAGER, owner));
	}

	private static Duration requirePositive(Duration value, String name) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalArgumentException(name + " 必须大于 0");
		}
		return value;
	}

	private static long nanos(Duration duration) {
		try {
			return Math.min(duration.toNanos(), MAX_NANOS);
		} catch (ArithmeticException e) {
			return MAX_NANOS;
		}
	}

	/** 本进程拿着的一把锁。重入时只加计数，计数回到 0 才真正释放 */
	private static final class Held {

		final String key;

		final String token;

		final LockWatchdog.Lease lease;

		final long fence;

		final Thread owner = Thread.currentThread();

		int count = 1;

		boolean released;

		Held(String key, String token, LockWatchdog.Lease lease, long fence) {
			this.key = key;
			this.token = token;
			this.lease = lease;
			this.fence = fence;
		}

		synchronized boolean heldNow() {
			return !released && lease.valid(System.nanoTime());
		}
	}

	private final class Handle implements LockHandle {

		private final String key;

		private final Held held;

		private volatile boolean closed;

		private boolean watching;

		Handle(String key, Held held) {
			this.key = key;
			this.held = held;
		}

		@Override
		public String key() {
			return key;
		}

		@Override
		public boolean isHeld() {
			return !closed && held.heldNow();
		}

		@Override
		public long fencingToken() {
			return held.fence;
		}

		@Override
		public synchronized void onLockLost(Runnable callback) {
			Objects.requireNonNull(callback, "callback");
			if (closed) {
				throw new IllegalStateException("锁句柄已关闭");
			}
			if (!watching) {
				watching = true;
				held.lease.onLoss(this, callback);
			}
		}

		@Override
		public void close() {
			close(false);
		}

		private void close(boolean afterCompletion) {
			synchronized (this) {
				if (closed) {
					return;
				}
				closed = true;
			}
			release(held, afterCompletion, this);
		}
	}
}
