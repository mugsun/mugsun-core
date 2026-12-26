package com.mugsun.core.tool.context;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 线程级用户上下文持有者：优先读取显式绑定的线程覆盖值，其次委托给已注册的 {@link UserContextProvider}。
 */
public final class UserContextHolder {

	private static final ThreadLocal<UserContext> OVERRIDE = new ThreadLocal<>();

	private static volatile UserContextProvider provider;

	private UserContextHolder() {
	}

	/** 注册全局用户上下文提供者（通常由应用启动时认证模块注册一次） */
	public static void setProvider(UserContextProvider userContextProvider) {
		provider = userContextProvider;
	}

	/** 当前是否已注册提供者 */
	public static UserContextProvider getProvider() {
		return provider;
	}

	/** 获取当前用户快照（线程覆盖优先，其次提供者） */
	public static Optional<UserContext> current() {
		UserContext bound = OVERRIDE.get();
		if (bound != null) {
			return Optional.of(bound);
		}
		UserContextProvider p = provider;
		return p == null ? Optional.empty() : p.current();
	}

	/** 当前用户主键，未登录返回 null */
	public static Long currentUserId() {
		return current().map(UserContext::userId).orElse(null);
	}

	/** 当前登录账号，未登录返回 null */
	public static String currentUsername() {
		return current().map(UserContext::username).orElse(null);
	}

	/** 在指定用户上下文内执行任务，退出时自动恢复原上下文 */
	public static <T> T execute(UserContext context, Supplier<T> action) {
		UserContext previous = OVERRIDE.get();
		if (context == null) {
			OVERRIDE.remove();
		} else {
			OVERRIDE.set(context);
		}
		try {
			return action.get();
		} finally {
			if (previous == null) {
				OVERRIDE.remove();
			} else {
				OVERRIDE.set(previous);
			}
		}
	}

	/** 在指定用户上下文内执行无返回值任务，退出时自动恢复原上下文 */
	public static void run(UserContext context, Runnable action) {
		execute(context, () -> {
			action.run();
			return null;
		});
	}

	/** 清理当前线程覆盖值 */
	public static void clear() {
		OVERRIDE.remove();
	}
}
