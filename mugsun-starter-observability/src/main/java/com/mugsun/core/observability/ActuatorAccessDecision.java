package com.mugsun.core.observability;

/** 受保护 Actuator 端点的一次鉴权结果，由过滤器映射为放行、401 或 403 */
public enum ActuatorAccessDecision {

	/** 已登录且有权限（或只要求登录时已登录）：放行到端点 */
	ALLOW,

	/** 未登录：401 */
	UNAUTHENTICATED,

	/** 已登录但无权限，或根本没有可用的鉴权实现：403 */
	FORBIDDEN
}
