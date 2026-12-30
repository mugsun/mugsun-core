package com.mugsun.core.datasource;

import com.mybatisflex.core.datasource.DataSourceKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;

/**
 * 读写分离线程上下文：提供「强制走主库」逃生口（如写后强一致读），支持嵌套可重入。
 */
public final class ReadOnlyContext {

	/** 默认主库数据源键 */
	public static final String DEFAULT_PRIMARY_KEY = "primary";

	/** 默认租户独立数据源键前缀 */
	public static final String TENANT_KEY_PREFIX = "tenant_";

	private static final List<String> DEFAULT_PROTECTED_PREFIXES = List.of(TENANT_KEY_PREFIX);

	private record ReadOnlyFrame(String primaryKey, List<String> protectedPrefixes) {
	}

	private static final ThreadLocal<Integer> FORCE_PRIMARY_DEPTH = ThreadLocal.withInitial(() -> 0);
	private static final ThreadLocal<Deque<ReadOnlyFrame>> READ_ONLY_FRAMES = new ThreadLocal<>();

	private ReadOnlyContext() {
	}

	/**
	 * 在当前作用域内强制走主库（忽略内部嵌套的 {@link ReadOnly} 路由）。
	 *
	 * <p>若调用点已处于 {@link ReadOnly} 副本上下文中，会显式将 {@link DataSourceKey} 栈顶切回主库并在
	 * {@code finally} 精确弹栈恢复副本键，同时保护 {@code tenant_*} 等受保护数据源路由键不被误切或误清。
	 *
	 * @param action 需在主库执行的操作
	 * @param <T>    返回值类型
	 * @return 操作返回值
	 */
	public static <T> T forcePrimary(Supplier<T> action) {
		FORCE_PRIMARY_DEPTH.set(FORCE_PRIMARY_DEPTH.get() + 1);
		boolean switchedToPrimary = false;
		Deque<ReadOnlyFrame> frames = READ_ONLY_FRAMES.get();
		if (frames != null && !frames.isEmpty()) {
			ReadOnlyFrame active = frames.peek();
			String primaryKey = active.primaryKey();
			String currentKey = DataSourceKey.get();
			if (currentKey != null && !currentKey.isBlank()
				&& !primaryKey.equals(currentKey)
				&& !matchesProtectedPrefix(currentKey, active.protectedPrefixes())) {
				DataSourceKey.use(primaryKey);
				switchedToPrimary = true;
			}
		}
		try {
			return action.get();
		} finally {
			if (switchedToPrimary) {
				DataSourceKey.clear();
			}
			int next = FORCE_PRIMARY_DEPTH.get() - 1;
			if (next <= 0) {
				FORCE_PRIMARY_DEPTH.remove();
			} else {
				FORCE_PRIMARY_DEPTH.set(next);
			}
		}
	}

	/**
	 * 在当前作用域内强制走主库（无返回值重载）。
	 *
	 * @param action 需在主库执行的操作
	 */
	public static void forcePrimary(Runnable action) {
		forcePrimary(() -> {
			action.run();
			return null;
		});
	}

	/** 当前线程是否处于强制主库作用域内。 */
	public static boolean isPrimaryForced() {
		return FORCE_PRIMARY_DEPTH.get() > 0;
	}

	/** 当前线程是否处于 {@link ReadOnly} 副本路由作用域内。 */
	public static boolean isReadOnlyActive() {
		Deque<ReadOnlyFrame> frames = READ_ONLY_FRAMES.get();
		return frames != null && !frames.isEmpty();
	}

	static void enterReadOnly(String primaryKey, List<String> protectedPrefixes) {
		String resolvedPrimary = primaryKey == null || primaryKey.isBlank() ? DEFAULT_PRIMARY_KEY : primaryKey.trim();
		List<String> resolvedPrefixes = (protectedPrefixes == null || protectedPrefixes.isEmpty())
			? DEFAULT_PROTECTED_PREFIXES
			: List.copyOf(protectedPrefixes);
		Deque<ReadOnlyFrame> frames = READ_ONLY_FRAMES.get();
		if (frames == null) {
			frames = new ArrayDeque<>();
			READ_ONLY_FRAMES.set(frames);
		}
		frames.push(new ReadOnlyFrame(resolvedPrimary, resolvedPrefixes));
	}

	static void exitReadOnly() {
		Deque<ReadOnlyFrame> frames = READ_ONLY_FRAMES.get();
		if (frames == null) {
			return;
		}
		if (!frames.isEmpty()) {
			frames.pop();
		}
		if (frames.isEmpty()) {
			READ_ONLY_FRAMES.remove();
		}
	}

	private static boolean matchesProtectedPrefix(String key, List<String> prefixes) {
		for (String prefix : prefixes) {
			if (prefix != null && !prefix.isBlank() && key.startsWith(prefix.trim())) {
				return true;
			}
		}
		return false;
	}
}
