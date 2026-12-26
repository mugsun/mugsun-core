package com.mugsun.core.tool.context;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 租户上下文提供者 SPI：与具体多租户实现解耦，供底层 starter 和跨服务组件统一读取或切换租户。
 */
public interface TenantContextProvider {

	/** 获取当前生效的租户编号，未设置返回空 */
	Optional<String> currentTenantId();

	/** 在指定租户上下文内执行动作，退出时恢复先前租户 */
	<T> T execute(String tenantId, Supplier<T> action);
}
