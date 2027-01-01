package com.mugsun.core.tx.outbox;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Locale;

/** 只在首次使用连接时检查数据库能力。 */
enum JdbcDialect {
	POSTGRES, MYSQL, MYSQL_8, ORACLE, SQL_SERVER, H2, OTHER;

	static JdbcDialect detect(DatabaseMetaData metadata) throws SQLException {
		String name = metadata.getDatabaseProductName().toLowerCase(Locale.ROOT);
		if (name.contains("postgres") || name.contains("gauss") || name.contains("kingbase")) {
			return POSTGRES;
		}
		if (name.contains("mariadb")) {
			return MYSQL;
		}
		if (name.contains("mysql")) {
			return metadata.getDatabaseMajorVersion() >= 8 ? MYSQL_8 : MYSQL;
		}
		if (name.contains("oracle") || name.startsWith("dm") || name.contains("dameng")) {
			return ORACLE;
		}
		if (name.contains("sql server")) {
			return SQL_SERVER;
		}
		return name.equals("h2") ? H2 : OTHER;
	}

	boolean duplicateKey(SQLException error) {
		int code = error.getErrorCode();
		// 23000 也涵盖外键和非空约束，必须结合厂商错误码判断。
		return "23505".equals(error.getSQLState())
			|| (this == ORACLE && (code == 1 || code == -6602 || code == 6602
				|| (error.getMessage() != null && error.getMessage().startsWith("ORA-00001:"))))
			|| ((this == MYSQL || this == MYSQL_8) && code == 1062)
			|| (this == SQL_SERVER && (code == 2601 || code == 2627));
	}

	String currentTimestampExpression() {
		return this == MYSQL || this == MYSQL_8 ? "CURRENT_TIMESTAMP(6)" : "CURRENT_TIMESTAMP";
	}

	String clockQuery() {
		return "SELECT " + currentTimestampExpression() + (this == ORACLE ? " FROM DUAL" : "");
	}
}
