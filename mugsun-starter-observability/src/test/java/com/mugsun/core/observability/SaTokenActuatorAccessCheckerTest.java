package com.mugsun.core.observability;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.stp.StpUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

/**
 * Sa-Token 适配器：未登录转 UNAUTHENTICATED、无权限转 FORBIDDEN、都通过转 ALLOW，
 * 与原单体过滤器在 Sa-Token 下的 401/403 语义逐项对应；权限码留空时只校验登录。
 */
class SaTokenActuatorAccessCheckerTest {

	private final SaTokenActuatorAccessChecker checker = new SaTokenActuatorAccessChecker();

	private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/metrics");

	@Test
	@DisplayName("未登录 → UNAUTHENTICATED")
	void notLogin() {
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::checkLogin)
					.thenThrow(NotLoginException.newInstance("login", NotLoginException.NOT_TOKEN,
							NotLoginException.NOT_TOKEN_MESSAGE, null));
			assertThat(checker.check(request, "sys:monitor:list"))
					.isEqualTo(ActuatorAccessDecision.UNAUTHENTICATED);
		}
	}

	@Test
	@DisplayName("已登录无权限码 → FORBIDDEN，且校验的是配置的权限码")
	void noPermission() {
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::checkLogin).thenAnswer(invocation -> null);
			stp.when(() -> StpUtil.checkPermission("sys:monitor:list"))
					.thenThrow(new NotPermissionException("sys:monitor:list"));
			assertThat(checker.check(request, "sys:monitor:list"))
					.isEqualTo(ActuatorAccessDecision.FORBIDDEN);
		}
	}

	@Test
	@DisplayName("登录且有权限码 → ALLOW")
	void allowed() {
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::checkLogin).thenAnswer(invocation -> null);
			stp.when(() -> StpUtil.checkPermission("sys:monitor:list"))
					.thenAnswer(invocation -> null);
			assertThat(checker.check(request, "sys:monitor:list")).isEqualTo(ActuatorAccessDecision.ALLOW);
		}
	}

	@Test
	@DisplayName("权限码留空 → 只校验登录")
	void blankPermissionSkipsPermissionCheck() {
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::checkLogin).thenAnswer(invocation -> null);
			assertThat(checker.check(request, "  ")).isEqualTo(ActuatorAccessDecision.ALLOW);
			assertThat(checker.check(request, null)).isEqualTo(ActuatorAccessDecision.ALLOW);
		}
	}
}
