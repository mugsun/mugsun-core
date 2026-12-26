package com.mugsun.core.web.jackson;

import java.util.Collection;

/**
 * 当前请求用户角色编码提供者：供 {@link MugsunViewResponseAdvice} 在动态模式下解析响应视图。
 * <p>未注册自定义 Bean 时，默认回落读取 {@code UserContextHolder.current()} 中的角色集合。
 */
@FunctionalInterface
public interface MugsunRoleSupplier {

	/**
	 * 返回当前用户拥有的角色编码集合（可为 {@code null} 或空集合，表示匿名或无角色，降级至默认视图）。
	 *
	 * @return 角色编码集合，或 {@code null}
	 */
	Collection<String> getRoles();
}
