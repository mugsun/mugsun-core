package com.mugsun.core.observability;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Sa-Token 实现：先校验登录（失败转未登录），再校验权限码（失败转无权限），与原单体里的门控语义一致。
 * <p>只有 classpath 上有 {@code StpUtil} 时才会被自动配置注册；异常只在这里翻译成枚举，不往外抛，
 * 这样换到别的鉴权框架时只需要换一个 {@link ActuatorAccessChecker} 实现。
 */
public final class SaTokenActuatorAccessChecker implements ActuatorAccessChecker {

	@Override
	public ActuatorAccessDecision check(HttpServletRequest request, String requiredPermission) {
		try {
			StpUtil.checkLogin();
		} catch (NotLoginException e) {
			return ActuatorAccessDecision.UNAUTHENTICATED;
		}
		if (requiredPermission != null && !requiredPermission.isBlank()) {
			try {
				StpUtil.checkPermission(requiredPermission.trim());
			} catch (NotPermissionException e) {
				return ActuatorAccessDecision.FORBIDDEN;
			}
		}
		return ActuatorAccessDecision.ALLOW;
	}
}
