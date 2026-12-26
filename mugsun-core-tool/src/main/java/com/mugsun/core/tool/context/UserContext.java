package com.mugsun.core.tool.context;

import java.util.Set;

/**
 * 当前登录用户快照（不可变）：与具体认证框架解耦，供持久层审计、数据权限、内部调用上下文等共享读取。
 *
 * @param userId      用户主键，可为 null
 * @param username    登录账号，可为 null
 * @param tenantId    租户编号，可为 null
 * @param deptId      部门主键，可为 null
 * @param roles       角色编码集合，永远非 null
 * @param permissions 权限编码集合，永远非 null
 */
public record UserContext(
	Long userId,
	String username,
	String tenantId,
	Long deptId,
	Set<String> roles,
	Set<String> permissions
) {

	public UserContext {
		roles = roles == null ? Set.of() : Set.copyOf(roles);
		permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
	}

	/** 仅包含基础身份的轻量快照 */
	public static UserContext of(Long userId, String username, String tenantId) {
		return new UserContext(userId, username, tenantId, null, Set.of(), Set.of());
	}

	public boolean hasRole(String role) {
		return role != null && roles.contains(role);
	}

	public boolean hasPermission(String permission) {
		return permission != null && permissions.contains(permission);
	}
}
