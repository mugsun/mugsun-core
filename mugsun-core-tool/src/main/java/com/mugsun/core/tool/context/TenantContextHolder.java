package com.mugsun.core.tool.context;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 租户上下文持有者：已注册 {@link TenantContextProvider} 时直接委托，未注册时使用内部 {@link ThreadLocal}。
 */
public final class TenantContextHolder {

	private static final ThreadLocal<String> LOCAL = new ThreadLocal<>();

	private static volatile TenantContextProvider provider;

	private TenantContextHolder() {
	}

	public static void setProvider(TenantContextProvider tenantContextProvider) {
		provider = tenantContextProvider;
	}

	public static TenantContextProvider getProvider() {
		return provider;
	}

	public static Optional<String> currentTenantId() {
		TenantContextProvider p = provider;
		if (p != null) {
			return p.currentTenantId();
		}
		String id = LOCAL.get();
		return id == null || id.isBlank() ? Optional.empty() : Optional.of(id);
	}

	public static <T> T execute(String tenantId, Supplier<T> action) {
		TenantContextProvider p = provider;
		if (p != null) {
			return p.execute(tenantId, action);
		}
		String previous = LOCAL.get();
		if (tenantId == null || tenantId.isBlank()) {
			LOCAL.remove();
		} else {
			LOCAL.set(tenantId);
		}
		try {
			return action.get();
		} finally {
			if (previous == null) {
				LOCAL.remove();
			} else {
				LOCAL.set(previous);
			}
		}
	}

	public static void run(String tenantId, Runnable action) {
		execute(tenantId, () -> {
			action.run();
			return null;
		});
	}

	public static void clear() {
		LOCAL.remove();
	}
}
