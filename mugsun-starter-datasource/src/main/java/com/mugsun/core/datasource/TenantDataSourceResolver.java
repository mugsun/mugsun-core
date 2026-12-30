package com.mugsun.core.datasource;

/**
 * 租户独立数据源解析 SPI：由多租户业务层按需实现并注册为 Spring Bean，
 * 供 {@link ReadOnlyReplicaAspect} 判断当前租户是否已路由至独立库或独立 Schema，
 * 防止读写分离切面将租户独立库流量劫持到平台共享只读副本。
 */
@FunctionalInterface
public interface TenantDataSourceResolver {

	/**
	 * 判断指定租户是否使用默认主库。
	 *
	 * @param tenantId 当前租户标识（可能为 {@code null} 或空串）
	 * @return {@code true} 表示当前租户使用默认主库（可安全参与读写分离），
	 *         {@code false} 表示已配置租户独立库或独立 Schema
	 */
	boolean isPrimaryDataSource(String tenantId);
}
