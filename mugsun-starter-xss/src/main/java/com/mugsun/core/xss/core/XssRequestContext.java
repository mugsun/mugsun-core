package com.mugsun.core.xss.core;

/**
 * 入站请求级 XSS 净化上下文：只在当前线程处于需要净化的 HTTP 请求内时激活，
 * 防止 JSON 反序列化器误伤内部 RPC、定时任务或 Redis 缓存反序列化。
 */
public final class XssRequestContext {

	private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

	private XssRequestContext() {
	}

	public static boolean isActive() {
		return Boolean.TRUE.equals(ACTIVE.get());
	}

	public static Boolean enter(boolean active) {
		Boolean previous = ACTIVE.get();
		if (active) {
			ACTIVE.set(Boolean.TRUE);
		} else {
			ACTIVE.remove();
		}
		return previous;
	}

	public static void restore(Boolean previous) {
		if (previous == null) {
			ACTIVE.remove();
		} else {
			ACTIVE.set(previous);
		}
	}
}
