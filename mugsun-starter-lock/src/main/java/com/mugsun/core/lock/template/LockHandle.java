package com.mugsun.core.lock.template;

/**
 * 拿到手的一把锁。用完要关闭，关闭就是释放；放在 try-with-resources 里最省事：
 *
 * <pre>{@code
 * Optional<LockHandle> lock = lockTemplate.tryLock("order:" + id);
 * if (lock.isEmpty()) {
 *     return;
 * }
 * try (LockHandle held = lock.get()) {
 *     // 这里同一时刻只有一个在执行
 * }
 * }</pre>
 */
public interface LockHandle extends AutoCloseable {

	/** 锁名，就是抢锁时传进来的那个，不带统一前缀 */
	String key();

	/**
	 * 锁是不是还在自己手里。关闭以后、固定租期到期以后、续期时发现锁已经不在了，都返回 false。
	 * 执行时间长、又不能接受两个同时执行的代码，可以在提交结果之前问一次。
	 */
	boolean isHeld();

	/**
	 * 读取本次持锁分配的隔离令牌。重入共享同一序号，受保护的资源应原子拒绝旧序号的写入。
	 *
	 * @return 正数表示令牌，未启用时为零
	 */
	default long fencingToken() {
		return 0;
	}

	/**
	 * 注册丢锁回调。发现令牌不匹配或租期耗尽时异步通知，正常释放不通知。
	 * 每个句柄仅首次注册生效，重入句柄独立注册。模板关闭时停止通知，回调应响应中断。
	 *
	 * @param callback 只执行一次的回调
	 * @throws UnsupportedOperationException 句柄实现不支持通知
	 */
	default void onLockLost(Runnable callback) {
		throw new UnsupportedOperationException("当前锁句柄不支持丢锁通知");
	}

	/** 释放。重复调用没有副作用；释放时连不上 Redis 只记一条警告，不抛异常，锁到期后自己放开 */
	@Override
	void close();
}
