package com.mugsun.core.tx.outbox;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 扩展列可以独立上线。按连接当前的目录、模式和标识符大小写探测。 */
record OutboxSchema(JdbcDialect dialect, boolean claimToken, boolean leaseRecoveries, boolean updatedAt) {

	static OutboxSchema detect(Connection connection, String table) throws SQLException {
		var metadata = connection.getMetaData();
		String schema;
		try {
			schema = connection.getSchema();
		} catch (SQLFeatureNotSupportedException ignored) {
			schema = null;
		}
		String upper = table.toUpperCase(Locale.ROOT);
		String lower = table.toLowerCase(Locale.ROOT);
		String preferred = metadata.storesUpperCaseIdentifiers() ? upper
			: metadata.storesLowerCaseIdentifiers() ? lower : table;
		Set<String> columns = new HashSet<>();
		for (String name : List.of(preferred, table, upper, lower).stream().distinct().toList()) {
			try (var rows = metadata.getColumns(connection.getCatalog(), schema, name, null)) {
				while (rows.next()) {
					// JDBC 模式中的下划线是通配符，避免相似表名误命中。
					if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
						columns.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
					}
				}
			}
			if (!columns.isEmpty()) {
				break;
			}
		}
		return new OutboxSchema(JdbcDialect.detect(metadata), columns.contains("claim_token"),
			columns.contains("lease_recovery_count"), columns.contains("updated_at"));
	}

	String clearLock() {
		return ", locked_by = NULL, locked_at = NULL" + (claimToken ? ", claim_token = NULL" : "");
	}
}
