package com.mugsun.core.datasource;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * 隔离 HikariCP 类引用的连接池超时收紧工具：仅在类路径存在 {@link HikariDataSource} 时加载。
 */
final class HikariPoolTimeoutConfigurer {

	private HikariPoolTimeoutConfigurer() {
	}

	static boolean tighten(DataSource ds, long timeoutMs) {
		HikariDataSource hikari = unwrapHikari(ds);
		if (hikari == null || hikari.getConnectionTimeout() <= timeoutMs) {
			return false;
		}
		if (hikari.getValidationTimeout() > timeoutMs) {
			hikari.setValidationTimeout(Math.max(250L, timeoutMs));
		}
		hikari.setConnectionTimeout(timeoutMs);
		return true;
	}

	private static HikariDataSource unwrapHikari(DataSource ds) {
		if (ds == null) {
			return null;
		}
		if (ds instanceof HikariDataSource hikari) {
			return hikari;
		}
		try {
			if (ds.isWrapperFor(HikariDataSource.class)) {
				return ds.unwrap(HikariDataSource.class);
			}
		} catch (SQLException | RuntimeException ignored) {
			// 非 HikariCP 实现跳过
		}
		return null;
	}
}
