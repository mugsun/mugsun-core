package com.mugsun.core.tx.outbox;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 基于标准 JDBC 的本地消息表实现：使用 CAS 状态更新认领批次，兼容 PostgreSQL / MySQL / H2 / 国产关系库。
 */
public class JdbcOutboxStore implements OutboxStore {

	private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
	private static final int MAX_ERROR_LEN = 1000;

	private final JdbcTemplate jdbc;
	private final String table;

	public JdbcOutboxStore(JdbcTemplate jdbc) {
		this(jdbc, "sys_tx_outbox");
	}

	public JdbcOutboxStore(JdbcTemplate jdbc, String tableName) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		if (tableName == null || !SAFE_TABLE.matcher(tableName).matches()) {
			throw new IllegalArgumentException("不合规的 Outbox 表名：" + tableName);
		}
		this.table = tableName;
	}

	/** 返回标准建表 DDL（适用于 PostgreSQL / MySQL / H2 测试环境快速建表） */
	public String createTableDdl() {
		return "CREATE TABLE IF NOT EXISTS " + table + " ("
			+ "id VARCHAR(64) PRIMARY KEY, "
			+ "topic VARCHAR(128) NOT NULL, "
			+ "tag VARCHAR(64) NOT NULL, "
			+ "aggregate_type VARCHAR(64) NOT NULL, "
			+ "aggregate_id VARCHAR(128) NOT NULL, "
			+ "tenant_id VARCHAR(64) NOT NULL, "
			+ "payload TEXT NOT NULL, "
			+ "headers TEXT NOT NULL, "
			+ "status VARCHAR(16) NOT NULL, "
			+ "retry_count INT NOT NULL DEFAULT 0, "
			+ "next_retry_at TIMESTAMP NOT NULL, "
			+ "locked_by VARCHAR(64), "
			+ "locked_at TIMESTAMP, "
			+ "created_at TIMESTAMP NOT NULL, "
			+ "sent_at TIMESTAMP, "
			+ "last_error VARCHAR(1024) NOT NULL DEFAULT ''"
			+ ")";
	}

	@Override
	public void insert(OutboxEvent event) {
		jdbc.update(
			"INSERT INTO " + table + " (id, topic, tag, aggregate_type, aggregate_id, tenant_id, payload, headers, "
				+ "status, retry_count, next_retry_at, created_at, last_error) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
			event.id(),
			event.topic(),
			event.tag(),
			event.aggregateType(),
			event.aggregateId(),
			event.tenantId(),
			event.payload(),
			encodeHeaders(event.headers()),
			event.status().name(),
			event.retryCount(),
			Timestamp.from(event.nextRetryAt()),
			Timestamp.from(event.createdAt()),
			truncate(event.lastError())
		);
	}

	@Override
	public List<OutboxEvent> claimBatch(String workerId, int limit, Instant now) {
		int safeLimit = Math.max(1, limit);
		List<OutboxEvent> candidates = jdbc.query(
			"SELECT id, topic, tag, aggregate_type, aggregate_id, tenant_id, payload, headers, "
				+ "status, retry_count, next_retry_at, created_at, last_error "
				+ "FROM " + table + " WHERE status = ? AND next_retry_at <= ? ORDER BY next_retry_at ASC, created_at ASC",
			ps -> {
				ps.setString(1, OutboxStatus.PENDING.name());
				ps.setTimestamp(2, Timestamp.from(now));
				ps.setMaxRows(safeLimit);
			},
			(rs, rowNum) -> mapRow(rs)
		);
		List<OutboxEvent> claimed = new ArrayList<>(candidates.size());
		Timestamp lockTs = Timestamp.from(now);
		for (OutboxEvent event : candidates) {
			int updated = jdbc.update(
				"UPDATE " + table + " SET status = ?, locked_by = ?, locked_at = ? WHERE id = ? AND status = ?",
				OutboxStatus.PROCESSING.name(), workerId, lockTs, event.id(), OutboxStatus.PENDING.name());
			if (updated == 1) {
				claimed.add(new OutboxEvent(
					event.id(), event.topic(), event.tag(), event.aggregateType(), event.aggregateId(),
					event.tenantId(), event.payload(), event.headers(), OutboxStatus.PROCESSING,
					event.retryCount(), event.nextRetryAt(), event.createdAt(), event.lastError()));
			}
		}
		return claimed;
	}

	@Override
	public void markSent(String eventId, String workerId, Instant sentAt) {
		jdbc.update(
			"UPDATE " + table + " SET status = ?, sent_at = ?, locked_by = NULL, locked_at = NULL, last_error = ''"
				+ " WHERE id = ? AND status = ? AND locked_by = ?",
			OutboxStatus.SENT.name(), Timestamp.from(sentAt), eventId,
			OutboxStatus.PROCESSING.name(), workerId);
	}

	@Override
	public void markRetry(String eventId, String workerId, int nextRetryCount, Instant nextRetryAt, String error) {
		jdbc.update(
			"UPDATE " + table + " SET status = ?, retry_count = ?, next_retry_at = ?, locked_by = NULL, locked_at = NULL, last_error = ?"
				+ " WHERE id = ? AND status = ? AND locked_by = ?",
			OutboxStatus.PENDING.name(), nextRetryCount, Timestamp.from(nextRetryAt), truncate(error), eventId,
			OutboxStatus.PROCESSING.name(), workerId);
	}

	@Override
	public void markDead(String eventId, String workerId, int retryCount, String error) {
		jdbc.update(
			"UPDATE " + table + " SET status = ?, retry_count = ?, locked_by = NULL, locked_at = NULL, last_error = ?"
				+ " WHERE id = ? AND status = ? AND locked_by = ?",
			OutboxStatus.DEAD.name(), retryCount, truncate(error), eventId,
			OutboxStatus.PROCESSING.name(), workerId);
	}

	@Override
	public int resetStaleProcessing(Instant staleBefore, Instant now) {
		return jdbc.update(
			"UPDATE " + table + " SET status = ?, locked_by = NULL, locked_at = NULL, next_retry_at = ? "
				+ "WHERE status = ? AND locked_at < ?",
			OutboxStatus.PENDING.name(), Timestamp.from(now), OutboxStatus.PROCESSING.name(), Timestamp.from(staleBefore));
	}

	private static OutboxEvent mapRow(ResultSet rs) throws SQLException {
		return new OutboxEvent(
			rs.getString("id"),
			rs.getString("topic"),
			rs.getString("tag"),
			rs.getString("aggregate_type"),
			rs.getString("aggregate_id"),
			rs.getString("tenant_id"),
			rs.getString("payload"),
			decodeHeaders(rs.getString("headers")),
			OutboxStatus.valueOf(rs.getString("status")),
			rs.getInt("retry_count"),
			rs.getTimestamp("next_retry_at").toInstant(),
			rs.getTimestamp("created_at").toInstant(),
			rs.getString("last_error")
		);
	}

	private static String encodeHeaders(Map<String, String> headers) {
		if (headers == null || headers.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, String> e : headers.entrySet()) {
			if (sb.length() > 0) {
				sb.append('\n');
			}
			sb.append(escape(e.getKey())).append('=').append(escape(e.getValue()));
		}
		return sb.toString();
	}

	private static Map<String, String> decodeHeaders(String raw) {
		if (raw == null || raw.isEmpty()) {
			return Map.of();
		}
		Map<String, String> map = new LinkedHashMap<>();
		for (String line : raw.split("\n")) {
			int idx = line.indexOf('=');
			if (idx > 0) {
				map.put(unescape(line.substring(0, idx)), unescape(line.substring(idx + 1)));
			}
		}
		return map;
	}

	private static String escape(String s) {
		if (s == null) {
			return "";
		}
		return s.replace("\\", "\\\\").replace("\n", "\\n").replace("=", "\\=");
	}

	private static String unescape(String s) {
		StringBuilder out = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '\\' && i + 1 < s.length()) {
				char next = s.charAt(++i);
				out.append(next == 'n' ? '\n' : next);
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	private static String truncate(String s) {
		if (s == null) {
			return "";
		}
		return s.length() <= MAX_ERROR_LEN ? s : s.substring(0, MAX_ERROR_LEN);
	}
}
