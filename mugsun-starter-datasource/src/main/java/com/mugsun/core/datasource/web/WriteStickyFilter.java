package com.mugsun.core.datasource.web;

import com.mugsun.core.datasource.ReadOnlyContext;
import com.mugsun.core.datasource.ReadReplicaProperties;
import com.mugsun.core.datasource.WriteStickyActor;
import com.mugsun.core.datasource.WriteStickyActorResolver;
import com.mugsun.core.datasource.WriteStickyTracker;
import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tool.context.UserContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 写后即读主库粘滞 Servlet 过滤器（默认顺序 {@link #ORDER}，排在认证上下文之后、控制器之前）：
 * <ul>
 *   <li>当 {@code mugsun.datasource.read-replica.enabled=true} 且粘滞窗口开启（默认 2s）时生效，关闭时零开销直通；</li>
 *   <li>返回 2xx 的非幂等写请求（POST/PUT/PATCH/DELETE，跳过配置排除路径）写入粘滞标记；</li>
 *   <li>紧随其后的 GET/HEAD 读请求若命中当前租户与操作人的粘滞窗口，自动包裹 {@link ReadOnlyContext#forcePrimary} 强制走主库。</li>
 * </ul>
 */
@Order(WriteStickyFilter.ORDER)
public class WriteStickyFilter extends OncePerRequestFilter {

	/** 过滤器默认顺序：排在认证上下文过滤器之后、MVC 控制器之前 */
	public static final int ORDER = -50;

	private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
	private static final Set<String> READ_METHODS = Set.of("GET", "HEAD");

	private final WriteStickyTracker tracker;
	private final ReadReplicaProperties properties;
	private final WriteStickyActorResolver actorResolver;

	/**
	 * Spring 容器注入主构造器。
	 *
	 * @param trackerProvider       粘滞窗口追踪器提供器
	 * @param properties            读写分离配置
	 * @param actorResolverProvider 可选主体解析 SPI 提供器（缺失时默认从 {@link UserContextHolder} 解析）
	 */
	@Autowired
	public WriteStickyFilter(ObjectProvider<WriteStickyTracker> trackerProvider,
							 ReadReplicaProperties properties,
							 ObjectProvider<WriteStickyActorResolver> actorResolverProvider) {
		this(trackerProvider == null ? null : trackerProvider.getIfAvailable(),
			properties,
			actorResolverProvider == null ? null : actorResolverProvider.getIfAvailable());
	}

	/**
	 * 直接参数构造器（便于编程式装配与单元测试）。
	 *
	 * @param tracker       粘滞窗口追踪器
	 * @param properties    读写分离配置
	 * @param actorResolver 可选主体解析器（为 {@code null} 时使用默认上下文解析器）
	 */
	public WriteStickyFilter(WriteStickyTracker tracker,
							 ReadReplicaProperties properties,
							 WriteStickyActorResolver actorResolver) {
		this.tracker = tracker;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.actorResolver = actorResolver == null ? this::resolveDefaultActor : actorResolver;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		if (tracker == null || !properties.isWriteStickyEffective()) {
			chain.doFilter(request, response);
			return;
		}
		String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(Locale.ROOT);
		if (READ_METHODS.contains(method)) {
			WriteStickyActor actor = safeResolveActor();
			if (actor != null && actor.actorId() != null && tracker.isSticky(actor.tenantId(), actor.actorId())) {
				runForcePrimary(request, response, chain);
				return;
			}
			chain.doFilter(request, response);
			return;
		}
		if (WRITE_METHODS.contains(method) && !isExcludedWritePath(request)) {
			WriteStickyActor beforeActor = safeResolveActor();
			chain.doFilter(request, response);
			int status = response.getStatus();
			if (status >= 200 && status < 300) {
				WriteStickyActor actor = beforeActor != null && beforeActor.actorId() != null
					? beforeActor
					: safeResolveActor();
				if (actor != null && actor.actorId() != null) {
					tracker.markWrite(actor.tenantId(), actor.actorId());
				}
			}
			return;
		}
		chain.doFilter(request, response);
	}

	private void runForcePrimary(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		ServletException[] servletEx = new ServletException[1];
		IOException[] ioEx = new IOException[1];
		ReadOnlyContext.forcePrimary(() -> {
			try {
				chain.doFilter(request, response);
			} catch (ServletException e) {
				servletEx[0] = e;
			} catch (IOException e) {
				ioEx[0] = e;
			}
		});
		if (servletEx[0] != null) {
			throw servletEx[0];
		}
		if (ioEx[0] != null) {
			throw ioEx[0];
		}
	}

	private WriteStickyActor safeResolveActor() {
		try {
			return actorResolver.resolve();
		} catch (RuntimeException ignored) {
			return null;
		}
	}

	private WriteStickyActor resolveDefaultActor() {
		return UserContextHolder.current()
			.map(user -> {
				String actorId = user.userId() != null
					? String.valueOf(user.userId())
					: (user.username() != null && !user.username().isBlank() ? user.username() : null);
				if (actorId == null) {
					return null;
				}
				String tenantId = TenantContextHolder.currentTenantId().orElse(properties.getDefaultTenantId());
				return new WriteStickyActor(tenantId, actorId);
			})
			.orElse(null);
	}

	private boolean isExcludedWritePath(HttpServletRequest request) {
		String uri = request.getRequestURI();
		if (uri == null) {
			return true;
		}
		String ctx = request.getContextPath();
		if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
			uri = uri.substring(ctx.length());
		}
		List<String> excluded = properties.getWriteStickyExcludedPaths();
		if (excluded == null || excluded.isEmpty()) {
			return false;
		}
		for (String rawPrefix : excluded) {
			if (rawPrefix == null || rawPrefix.isBlank()) {
				continue;
			}
			String prefix = rawPrefix.trim();
			if (uri.equals(prefix) || uri.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}
}
