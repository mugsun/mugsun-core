package com.mugsun.core.web.jackson;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 视图解析器：将视图名或角色编码映射至 {@link Views} 层级 Class。
 * <p>内置四级优先级：{@code summary}(0) → {@code detail}(1) → {@code admin}(2) → {@code superadmin}(3)。
 * 未知视图名或未命中任何角色时遵循最小权限原则，降级至默认视图（缺省 {@link Views.Summary}）。
 */
public class MugsunViewResolver {

	private static final Map<String, String> BUILTIN_ROLE_MAPPING = Map.of(
		"super_admin", "superadmin",
		"superadmin", "superadmin",
		"administrator", "superadmin",
		"admin", "admin"
	);

	private final MugsunJacksonProperties.View viewProperties;
	private final Map<String, Class<?>> viewMapping = new ConcurrentHashMap<>();
	private final Map<String, Integer> priorityMapping = new ConcurrentHashMap<>();

	/**
	 * 创建视图解析器并注册内置四级视图（summary / detail / admin / superadmin）。
	 *
	 * @param viewProperties 视图配置属性；为 {@code null} 时使用默认配置
	 */
	public MugsunViewResolver(MugsunJacksonProperties.View viewProperties) {
		this.viewProperties = viewProperties == null ? new MugsunJacksonProperties.View() : viewProperties;
		registerView("summary", Views.Summary.class, 0);
		registerView("list", Views.Summary.class, 0);
		registerView("detail", Views.Detail.class, 1);
		registerView("admin", Views.Admin.class, 2);
		registerView("superadmin", Views.SuperAdmin.class, 3);
		registerView("super_admin", Views.SuperAdmin.class, 3);
		registerView("administrator", Views.SuperAdmin.class, 3);
	}

	/**
	 * 注册或覆盖自定义视图层级。
	 *
	 * @param name      视图名称（不区分大小写）
	 * @param viewClass 视图 Class（建议继承 {@link Views} 中的接口）
	 * @param priority  权限优先级（数值越大权限越高）
	 */
	public void registerView(String name, Class<?> viewClass, int priority) {
		if (name == null || name.isBlank() || viewClass == null) {
			return;
		}
		String key = name.trim().toLowerCase(Locale.ROOT);
		viewMapping.put(key, viewClass);
		priorityMapping.put(key, priority);
	}

	/**
	 * 按视图名称解析视图 Class；未知名称降级为 {@link Views.Summary}。
	 *
	 * @param viewName 视图名称（不区分大小写）
	 * @return 解析得到的视图 Class
	 */
	public Class<?> resolve(String viewName) {
		if (viewName == null || viewName.isBlank()) {
			return Views.Summary.class;
		}
		return viewMapping.getOrDefault(viewName.trim().toLowerCase(Locale.ROOT), Views.Summary.class);
	}

	/**
	 * 按角色编码集合解析视图：多角色取最高优先级，均未命中时回落至 {@link #getDefaultView()}。
	 *
	 * @param roles 角色编码集合
	 * @return 解析得到的最高权限视图 Class
	 */
	public Class<?> resolveByRoles(Collection<String> roles) {
		if (roles == null || roles.isEmpty()) {
			return getDefaultView();
		}
		Map<String, String> effectiveMapping = new LinkedHashMap<>(BUILTIN_ROLE_MAPPING);
		if (viewProperties.getRoleMapping() != null) {
			viewProperties.getRoleMapping().forEach((k, v) -> {
				if (k != null && v != null) {
					effectiveMapping.put(k.trim().toLowerCase(Locale.ROOT), v.trim().toLowerCase(Locale.ROOT));
				}
			});
		}

		String bestView = null;
		int bestPriority = Integer.MIN_VALUE;
		for (String rawRole : roles) {
			if (rawRole == null || rawRole.isBlank()) {
				continue;
			}
			String role = rawRole.trim().toLowerCase(Locale.ROOT);
			String viewName = effectiveMapping.get(role);
			if (viewName != null && viewMapping.containsKey(viewName)) {
				int priority = priorityMapping.getOrDefault(viewName, -1);
				if (priority > bestPriority) {
					bestPriority = priority;
					bestView = viewName;
				}
			}
		}
		return bestView != null ? resolve(bestView) : getDefaultView();
	}

	/**
	 * 便捷重载：解析逗号分隔的角色字符串。
	 *
	 * @param commaSeparatedRoles 逗号分隔的角色编码串
	 * @return 解析得到的最高权限视图 Class
	 */
	public Class<?> resolveByRole(String commaSeparatedRoles) {
		if (commaSeparatedRoles == null || commaSeparatedRoles.isBlank()) {
			return getDefaultView();
		}
		return resolveByRoles(Arrays.asList(commaSeparatedRoles.split(",")));
	}

	/**
	 * 返回配置的默认降级视图（缺省 {@link Views.Summary}）。
	 *
	 * @return 默认视图 Class
	 */
	public Class<?> getDefaultView() {
		return resolve(viewProperties.getDefaultView());
	}
}
