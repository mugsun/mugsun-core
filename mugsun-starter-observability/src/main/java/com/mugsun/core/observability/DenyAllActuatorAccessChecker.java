package com.mugsun.core.observability;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 默认兜底鉴权：没有任何鉴权实现时用它，受保护端点一律拒绝。
 * <p>宁可配错时 403，也不能让 {@code metrics}、{@code env} 这类端点在没人管的情况下裸奔。
 */
public final class DenyAllActuatorAccessChecker implements ActuatorAccessChecker {

	@Override
	public ActuatorAccessDecision check(HttpServletRequest request, String requiredPermission) {
		return ActuatorAccessDecision.FORBIDDEN;
	}
}
