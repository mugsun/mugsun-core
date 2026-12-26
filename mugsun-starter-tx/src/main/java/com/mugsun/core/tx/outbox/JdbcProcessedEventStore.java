package com.mugsun.core.tx.outbox;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 基于主键唯一约束的 JDBC 幂等去重表实现：应在消费者业务事务内调用 {@link #tryMarkProcessed}，
 * 业务失败回滚时去重记录一并回滚，确保重试时仍能正确执行。
 */
public class JdbcProcessedEventStore implements ProcessedEventStore {

	private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

	private final JdbcTemplate jdbc;
	private final String table;

	public JdbcProcessedEventStore(JdbcTemplate jdbc) {
		this(jdbc, "sys_tx_processed_event");
	}

	public JdbcProcessedEventStore(JdbcTemplate jdbc, String tableName) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		if (tableName == null || !SAFE_TABLE.matcher(tableName).matches()) {
			throw new IllegalArgumentException("不合规的幂等去重表名：" + tableName);
		}
		this.table = tableName;
	}

	public String createTableDdl() {
		return "CREATE TABLE IF NOT EXISTS " + table + " ("
			+ "consumer_group VARCHAR(64) NOT NULL, "
			+ "event_id VARCHAR(64) NOT NULL, "
			+ "processed_at TIMESTAMP NOT NULL, "
			+ "PRIMARY KEY (consumer_group, event_id)"
			+ ")";
	}

	@Override
	public boolean tryMarkProcessed(String consumerGroup, String eventId, Instant processedAt) {
		Integer exists = jdbc.queryForObject(
			"SELECT COUNT(1) FROM " + table + " WHERE consumer_group = ? AND event_id = ?",
			Integer.class, consumerGroup, eventId);
		if (exists != null && exists > 0) {
			return false;
		}
		try {
			jdbc.update(
				"INSERT INTO " + table + " (consumer_group, event_id, processed_at) VALUES (?, ?, ?)",
				consumerGroup, eventId, Timestamp.from(processedAt));
			return true;
		} catch (DuplicateKeyException dup) {
			return false;
		}
	}
}
