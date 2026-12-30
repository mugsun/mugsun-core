package com.mugsun.core.datasource;

import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;

/**
 * 只读副本可观测指标注册 SPI：默认在类路径存在 Micrometer {@code MeterRegistry} Bean 时自动装配，
 * 暴露 {@code mugsun.db.replica.healthy} 与 {@code mugsun.db.replica.lag.seconds} 两项 Gauge 指标。
 */
@FunctionalInterface
public interface ReplicaMetricsRegistrar {

	/**
	 * 为指定副本键注册健康状态与复制延迟指标。
	 *
	 * @param key                副本数据源键
	 * @param healthySupplier    当前健康状态提供器（{@code true} 对应 1.0，{@code false} 对应 0.0）
	 * @param lagSecondsSupplier 当前复制延迟（秒）提供器
	 */
	void register(String key, BooleanSupplier healthySupplier, DoubleSupplier lagSecondsSupplier);
}
