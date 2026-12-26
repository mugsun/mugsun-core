package com.mugsun.core.observability;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Actuator 端点鉴权 SPI：每个接入方（Sa-Token、Spring Security、自研登录态）实现一个 Bean 即可，
 * 门控过滤器不绑定任何具体安全框架。
 * <p>应用自己注册一个本接口的 Bean 会覆盖内置实现；classpath 上有 Sa-Token 时默认注册
 * {@link SaTokenActuatorAccessChecker}（登录 + {@code mugsun.observability.required-permission} 权限码）；
 * 两者都没有时过滤器按 fail-closed 直接拒绝（见 {@link DenyAllActuatorAccessChecker}）。
 */
@FunctionalInterface
public interface ActuatorAccessChecker {

	/**
	 * 校验当前请求是否具备访问 Actuator 端点的认证与权限。
	 *
	 * @param request 当前请求（可从中取登录态、请求头等）
	 * @param requiredPermission 所需权限码，配置留空时为空串或 {@code null}，实现只校验登录即可
	 * @return 放行、未登录或无权限；返回 {@code null} 按拒绝处理（fail-closed 兜底）
	 */
	ActuatorAccessDecision check(HttpServletRequest request, String requiredPermission);
}
