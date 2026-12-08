package com.mugsun.core.tool.context;

import java.util.Optional;

/**
 * 用户上下文提供者 SPI：由认证层（如 Sa-Token 或网关透传拦截器）注册实现，
 * 让核心持久层、审计层、数据权限层无需反向依赖认证框架。
 */
@FunctionalInterface
public interface UserContextProvider {

	/** 获取当前线程/请求绑定的用户快照，未登录返回空 */
	Optional<UserContext> current();
}
