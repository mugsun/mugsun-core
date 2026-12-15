package com.mugsun.core.http;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 单个客户端的舱壁：信号量限制「同时在飞」的调用数，名额满了按配置等待或立刻拒绝。
 *
 * <p>与 resilience4j 的 Bulkhead 同义（maxConcurrentCalls + maxWaitDuration），
 * 但只用 JDK 信号量实现，不把 resilience4j 变成每个使用方都要背的传递依赖——
 * 语义面就是这两个数，本类足够。公平模式：先到先得，避免慢调用饿死后面的请求。
 */
public final class Bulkhead {

	private final String name;

	private final int maxConcurrentCalls;

	private final long maxWaitMillis;

	private final Semaphore permits;

	public Bulkhead(String name, int maxConcurrentCalls, Duration maxWaitDuration) {
		if (maxConcurrentCalls < 1) {
			throw new IllegalArgumentException("舱壁的并发上限至少是 1：" + name);
		}
		this.name = name;
		this.maxConcurrentCalls = maxConcurrentCalls;
		this.maxWaitMillis = maxWaitDuration == null ? 0 : Math.max(0, maxWaitDuration.toMillis());
		this.permits = new Semaphore(maxConcurrentCalls, true);
	}

	public String name() {
		return name;
	}

	public int maxConcurrentCalls() {
		return maxConcurrentCalls;
	}

	/** 剩多少名额（主要给测试与将来的指标用） */
	public int availablePermits() {
		return permits.availablePermits();
	}

	/**
	 * 占一个名额：{@code maxWaitDuration=0} 时满了直接返回 {@code false}；
	 * 等待中被中断时恢复中断标志并返回 {@code false}（调用方抛 BulkheadFullException，
	 * 且中断原因保留在当前线程的标志里）。
	 */
	public boolean tryAcquire() {
		try {
			if (maxWaitMillis <= 0) {
				return permits.tryAcquire();
			}
			return permits.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	/** 还一个名额；多还会被信号量自然忽略后的计数上限拦住，故调用方必须严格配对调用 */
	public void release() {
		if (permits.availablePermits() < maxConcurrentCalls) {
			permits.release();
		}
	}
}
