package com.mugsun.core.datasource;

/**
 * 写后即读主库粘滞窗口的当前请求主体解析 SPI：
 * 未显式注册自定义 Bean 时，默认从 {@link com.mugsun.core.tool.context.UserContextHolder}
 * 与 {@link com.mugsun.core.tool.context.TenantContextHolder} 解析当前操作人。
 */
@FunctionalInterface
public interface WriteStickyActorResolver {

	/**
	 * 解析当前线程/请求对应的粘滞主体。
	 *
	 * @return 当前主体，未认证或无上下文时返回 {@code null}
	 */
	WriteStickyActor resolve();
}
