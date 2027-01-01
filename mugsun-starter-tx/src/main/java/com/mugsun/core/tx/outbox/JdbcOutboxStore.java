package com.mugsun.core.tx.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.function.SingletonSupplier;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

/**
 * 基于标准 JDBC 的本地消息表实现：使用 CAS 状态更新认领批次，兼容 PostgreSQL / MySQL / Oracle / H2 / 国产关系库。
 */
public class JdbcOutboxStore implements OutboxStore {

	private static final Logger log = LoggerFactory.getLogger(JdbcOutboxStore.class);
	private final LongAdder quarantined = new LongAdder();
	private volatile OutboxSchema schema;

	private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
	private static final int MAX_ERROR_LEN = 1000;

	private final JdbcTemplate jdbc;
	private final String table;
	private final boolean useDatabaseClock;
	private final SingletonSupplier<TransactionTemplate> claimTransaction;

	/**
	 * 使用默认表名 {@code sys_tx_outbox} 创建本地消息表存储实现。
	 *
	 * @param jdbc Spring {@link JdbcTemplate}
	 */
	public JdbcOutboxStore(JdbcTemplate jdbc) {
		this(jdbc, "sys_tx_outbox");
	}

	/**
	 * 使用指定表名创建本地消息表存储实现。
	 *
	 * @param jdbc      Spring {@link JdbcTemplate}
	 * @param tableName 合规的表名（仅允许字母、数字与下划线）
	 */
	public JdbcOutboxStore(JdbcTemplate jdbc, String tableName) {
		this(jdbc, tableName, true);
	}

	/**
	 * 创建本地消息表存储，默认使用数据库时间。历史数据导入或使用显式模拟时钟时可保留事件时间。
	 *
	 * @param jdbc Spring JDBC 模板
	 * @param tableName 本地消息表名
	 * @param useDatabaseClock 是否由数据库为新事件设置创建时间和立即投递时间
	 */
	public JdbcOutboxStore(JdbcTemplate jdbc, String tableName, boolean useDatabaseClock) {
		this(jdbc, tableName, useDatabaseClock, null);
	}

	JdbcOutboxStore(JdbcTemplate jdbc, String tableName, boolean useDatabaseClock, PlatformTransactionManager manager) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		if (tableName == null || !SAFE_TABLE.matcher(tableName).matches()) {
			throw new IllegalArgumentException("不合规的 Outbox 表名：" + tableName);
		}
		this.table = tableName;
		this.useDatabaseClock = useDatabaseClock;
		this.claimTransaction = SingletonSupplier.of(() -> claimTemplate(manager));
	}

	private TransactionTemplate claimTemplate(PlatformTransactionManager manager) {
		DataSource source = dataSource();
		if (!(manager instanceof DataSourceTransactionManager local && source.equals(local.getDataSource()))
			&& !OutboxTransaction.manages(manager, source)) {
			manager = OutboxTransaction.defaultTransactionManager(source);
		}
		var template = new TransactionTemplate(manager);
		template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		return template;
	}

	/**
	 * 返回标准建表 DDL（适用于 PostgreSQL / MySQL / H2 测试环境快速建表）。
	 *
	 * @return 建表 SQL 语句
	 */
	public String createTableDdl() {
		return "CREATE TABLE IF NOT EXISTS " + table + " ("
			+ "id VARCHAR(64) PRIMARY KEY, "
			+ "topic VARCHAR(128) NOT NULL, "
			+ "tag VARCHAR(64) DEFAULT '', "
			+ "aggregate_type VARCHAR(64) DEFAULT '', "
			+ "aggregate_id VARCHAR(128) DEFAULT '', "
			+ "tenant_id VARCHAR(64) DEFAULT '', "
			+ "payload TEXT, "
			+ "headers TEXT, "
			+ "status VARCHAR(16) NOT NULL, "
			+ "retry_count INT NOT NULL DEFAULT 0, "
			+ "next_retry_at TIMESTAMP(6) NOT NULL, "
			+ "locked_by VARCHAR(64), "
			+ "locked_at TIMESTAMP(6), "
			+ "claim_token VARCHAR(64), "
			+ "lease_recovery_count INT NOT NULL DEFAULT 0, "
			+ "created_at TIMESTAMP(6) NOT NULL, "
			+ "sent_at TIMESTAMP(6), "
			+ "last_error VARCHAR(1024) DEFAULT ''"
			+ ")";
	}

	/** 返回供迁移脚本分别执行的到期扫描和僵尸锁回收索引。 */
	public List<String> createIndexesDdl() {
		return List.of(
			"CREATE INDEX idx_" + table + "_due ON " + table + " (status, next_retry_at, created_at, id)",
			"CREATE INDEX idx_" + table + "_lease ON " + table + " (status, locked_at)");
	}

	/** 当前存储实例成功隔离的非法记录数。 */
	public long quarantinedCount() {
		return quarantined.sum();
	}

	DataSource dataSource() {
		return Objects.requireNonNull(jdbc.getDataSource());
	}

	private OutboxSchema schema() {
		OutboxSchema current = schema;
		if (current == null) {
			current = Objects.requireNonNull(jdbc.execute(
				(ConnectionCallback<OutboxSchema>) connection -> OutboxSchema.detect(connection, table)));
			schema = current;
		}
		return current;
	}

	Instant databaseNow() {
		return Objects.requireNonNull(jdbc.queryForObject(schema().dialect().clockQuery(), Timestamp.class)).toInstant();
	}

	/** 对齐 TIMESTAMP(6) 微秒列精度，避免 Linux 纳秒时间写入 H2/PG/MySQL 四舍五入进位导致即刻认领错过。 */
	private static Timestamp toTimestamp(Instant instant) {
		return Timestamp.from(instant.truncatedTo(ChronoUnit.MICROS));
	}

	@Override
	public void insert(OutboxEvent event) {
		OutboxSchema schema = schema();
		boolean fresh = useDatabaseClock && event.status() == OutboxStatus.PENDING && event.retryCount() == 0;
		String created = fresh ? schema.dialect().currentTimestampExpression() : "?";
		String due = fresh && event.immediate() ? created : "?";
		List<Object> args = new ArrayList<>(List.of(event.id(), event.topic(), event.tag(), event.aggregateType(),
			event.aggregateId(), event.tenantId(), event.payload(), encodeHeaders(event.headers()),
			event.status().name(), event.retryCount(), truncate(event.lastError())));
		if (!fresh || !event.immediate()) {
			args.add(toTimestamp(event.nextRetryAt()));
		}
		if (!fresh) {
			args.add(toTimestamp(event.createdAt()));
			if (schema.updatedAt()) {
				args.add(toTimestamp(event.createdAt()));
			}
		}
		jdbc.update("INSERT INTO " + table + " (id, topic, tag, aggregate_type, aggregate_id, tenant_id, payload, headers,"
			+ " status, retry_count, last_error, next_retry_at, created_at" + (schema.updatedAt() ? ", updated_at" : "")
			+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, " + due + ", " + created
			+ (schema.updatedAt() ? ", " + created : "") + ")", args.toArray());
	}

	@Override
	public List<OutboxEvent> claimBatch(String workerId, int limit, Instant now) {
		return claim(OutboxClaim.legacy(schema(), workerId), limit, now);
	}

	@Override
	public List<OutboxEvent> claimBatch(String workerId, int limit, Instant now, String claimToken) {
		return claim(OutboxClaim.create(schema(), workerId, claimToken), limit, now);
	}

	private record Candidate(String id, Integer retryCount, String status) {}

	private List<OutboxEvent> claim(OutboxClaim claim, int limit, Instant now) {
		// 显式批量调用保留调用方事务。调度线程没有业务事务，认领提交后才能返回并调用发布器。
		if (TransactionSynchronizationManager.isActualTransactionActive() && OutboxTransaction.enlisted(dataSource())) {
			return claimInTransaction(claim, limit, now);
		}
		return Objects.requireNonNull(claimTransaction.obtain().execute(status -> {
			if (!OutboxTransaction.enlisted(dataSource())) {
				throw new IllegalStateException("Outbox 认领事务未绑定到当前数据源");
			}
			return claimInTransaction(claim, limit, now);
		}));
	}

	private List<OutboxEvent> claimInTransaction(OutboxClaim claim, int limit, Instant now) {
		int size = Math.clamp(limit, 1, OutboxProperties.MAX_BATCH_SIZE);
		Timestamp timestamp = toTimestamp(now);
		List<Candidate> candidates = candidates(size, timestamp);
		List<OutboxEvent> result = new ArrayList<>(candidates.size());
		for (Candidate candidate : candidates) {
			if (!"PENDING".equals(candidate.status())) {
				quarantineInvalidStatus(candidate);
				continue;
			}
			List<Object> args = new ArrayList<>();
			args.add(claim.owner());
			args.add(timestamp);
			if (schema().claimToken()) {
				args.add(claim.token());
			}
			args.add(candidate.id());
			String retryCheck = "retry_count IS NULL";
			if (candidate.retryCount() != null) {
				retryCheck = "retry_count = ?";
				args.add(candidate.retryCount());
			}
			args.add(timestamp);
			int updated = jdbc.update("UPDATE " + table + " SET status = 'PROCESSING', locked_by = ?, locked_at = ?"
				+ (schema().claimToken() ? ", claim_token = ?" : "")
				+ " WHERE id = ? AND status = 'PENDING' AND " + retryCheck
				+ " AND (next_retry_at <= ? OR next_retry_at IS NULL)", args.toArray());
			if (updated == 1) {
				loadClaim(candidate.id(), claim, result);
			}
		}
		return result;
	}

	private List<Candidate> candidates(int size, Timestamp now) {
		JdbcDialect dialect = schema().dialect();
		String hint = dialect == JdbcDialect.SQL_SERVER ? " WITH (UPDLOCK, READPAST, ROWLOCK)" : "";
		String suffix = switch (dialect) {
			case POSTGRES, MYSQL_8 -> " LIMIT " + size + " FOR UPDATE SKIP LOCKED";
			case ORACLE -> " FOR UPDATE SKIP LOCKED";
			default -> "";
		};
		String sql = "SELECT id, retry_count, status FROM " + table + hint
			+ " WHERE (status = 'PENDING' AND (next_retry_at <= ? OR next_retry_at IS NULL))"
			+ " OR status IS NULL OR status NOT IN ('PENDING','PROCESSING','SENT','DEAD')"
			+ " ORDER BY next_retry_at, created_at, id" + suffix;
		return jdbc.query(sql, ps -> {
			ps.setTimestamp(1, now);
			ps.setMaxRows(size);
			if (dialect == JdbcDialect.ORACLE) {
				ps.setFetchSize(size);
			}
		}, (rs, row) -> {
			int retry = rs.getInt("retry_count");
			Integer count = rs.wasNull() ? null : retry;
			return new Candidate(rs.getString("id"), count, rs.getString("status"));
		});
	}

	private void loadClaim(String id, OutboxClaim claim, List<OutboxEvent> result) {
		List<Object> args = new ArrayList<>();
		args.add(id);
		String where = " WHERE id = ? AND status = 'PROCESSING'" + claim.predicate(args, true);
		String reason = jdbc.query("SELECT id, topic, tag, aggregate_type, aggregate_id, tenant_id, payload, headers,"
			+ " status, retry_count, next_retry_at, created_at, last_error FROM " + table + where,
			(ResultSetExtractor<String>) rs -> {
				if (!rs.next()) {
					return null;
				}
				try {
					result.add(mapRow(rs));
					return null;
				} catch (IllegalArgumentException | NullPointerException malformed) {
					return "invalid event: " + malformed.getMessage();
				}
			}, args.toArray());
		// 先关闭查询结果集，再隔离坏行。连接、SQL 和驱动故障仍交由上层处理。
		if (reason != null) {
			quarantine(id, where, args, reason);
		}
	}

	private void quarantineInvalidStatus(Candidate candidate) {
		List<Object> args = new ArrayList<>();
		args.add(candidate.id());
		String condition = "status IS NULL";
		if (candidate.status() != null) {
			condition = "status = ?";
			args.add(candidate.status());
		}
		quarantine(candidate.id(), " WHERE id = ? AND " + condition, args, "invalid outbox status");
	}

	private void quarantine(String id, String where, List<Object> args, String reason) {
		args.addFirst(truncate(reason));
		if (jdbc.update("UPDATE " + table + " SET status = 'DEAD', last_error = ?" + schema().clearLock()
			+ where, args.toArray()) == 1) {
			quarantined.increment();
			log.warn("Outbox 非法事件已隔离 id={} reason={}", id, reason);
		}
	}

	@Override
	public void markSent(String eventId, String workerId, Instant sentAt) {
		tryMarkSent(eventId, workerId, sentAt);
	}

	@Override
	public void markRetry(String eventId, String workerId, int count, Instant nextRetryAt, String error) {
		tryMarkRetry(eventId, workerId, count, nextRetryAt, error);
	}

	@Override
	public void markDead(String eventId, String workerId, int count, String error) {
		tryMarkDead(eventId, workerId, count, error);
	}

	@Override
	public boolean tryMarkSent(String eventId, String workerId, Instant sentAt) {
		return sent(eventId, OutboxClaim.legacy(schema(), workerId), sentAt);
	}

	@Override
	public boolean tryMarkSent(String eventId, String workerId, String claimToken, Instant sentAt) {
		return sent(eventId, OutboxClaim.create(schema(), workerId, claimToken), sentAt);
	}

	private boolean sent(String id, OutboxClaim claim, Instant sentAt) {
		return finish(id, claim, "status = 'SENT', sent_at = ?, last_error = ?", toTimestamp(sentAt), "");
	}

	@Override
	public boolean tryMarkRetry(String eventId, String workerId, int count, Instant nextRetryAt, String error) {
		return retry(eventId, OutboxClaim.legacy(schema(), workerId), count, nextRetryAt, error);
	}

	@Override
	public boolean tryMarkRetry(String eventId, String workerId, String claimToken, int count,
								Instant nextRetryAt, String error) {
		return retry(eventId, OutboxClaim.create(schema(), workerId, claimToken), count, nextRetryAt, error);
	}

	private boolean retry(String id, OutboxClaim claim, int count, Instant nextRetryAt, String error) {
		return finish(id, claim, "status = 'PENDING', retry_count = ?, next_retry_at = ?, last_error = ?",
			count, toTimestamp(nextRetryAt), truncate(error));
	}

	@Override
	public boolean tryMarkDead(String eventId, String workerId, int count, String error) {
		return dead(eventId, OutboxClaim.legacy(schema(), workerId), count, error);
	}

	@Override
	public boolean tryMarkDead(String eventId, String workerId, String claimToken, int count, String error) {
		return dead(eventId, OutboxClaim.create(schema(), workerId, claimToken), count, error);
	}

	private boolean dead(String id, OutboxClaim claim, int count, String error) {
		return finish(id, claim, "status = 'DEAD', retry_count = ?, last_error = ?", count, truncate(error));
	}

	@Override
	public boolean releaseClaim(String eventId, String workerId, String claimToken, Instant now) {
		return finish(eventId, OutboxClaim.create(schema(), workerId, claimToken),
			"status = 'PENDING', next_retry_at = ?", toTimestamp(now));
	}

	private boolean finish(String id, OutboxClaim claim, String assignments, Object... values) {
		List<Object> args = new ArrayList<>(java.util.Arrays.asList(values));
		args.add(id);
		String where = " WHERE id = ? AND status = 'PROCESSING'" + claim.predicate(args, false);
		return jdbc.update("UPDATE " + table + " SET " + assignments + schema().clearLock() + where,
			args.toArray()) == 1;
	}

	@Override
	public boolean isClaimedBy(String eventId, String workerId) {
		return owned(eventId, OutboxClaim.legacy(schema(), workerId), null);
	}

	@Override
	public boolean isClaimedBy(String eventId, String workerId, Instant leaseCutoff) {
		return owned(eventId, OutboxClaim.legacy(schema(), workerId), leaseCutoff);
	}

	@Override
	public boolean isClaimedBy(String eventId, String workerId, String claimToken, Instant leaseCutoff) {
		return owned(eventId, OutboxClaim.create(schema(), workerId, claimToken), leaseCutoff);
	}

	private boolean owned(String id, OutboxClaim claim, Instant cutoff) {
		List<Object> args = new ArrayList<>();
		args.add(id);
		String where = " WHERE id = ? AND status = 'PROCESSING'" + claim.predicate(args, false);
		if (cutoff != null) {
			where += " AND locked_at > ?";
			args.add(toTimestamp(cutoff));
		}
		return Integer.valueOf(1).equals(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + where,
			Integer.class, args.toArray()));
	}

	@Override
	public int resetStaleProcessing(Instant staleBefore, Instant now) {
		return resetStaleProcessing(staleBefore, now, 0);
	}

	@Override
	public int resetStaleProcessing(Instant staleBefore, Instant now, int maxRetries) {
		return resetStaleProcessing(staleBefore, now, maxRetries, OutboxProperties.DEFAULT_MAX_LEASE_RECOVERIES);
	}

	@Override
	public int resetStaleProcessing(Instant staleBefore, Instant now, int maxRetries, int maxLeaseRecoveries) {
		String where = " WHERE status = 'PROCESSING' AND locked_at <= ?";
		String update = "UPDATE " + table + " SET ";
		String clear = schema().clearLock();
		if (!schema().leaseRecoveries()) {
			// 旧表没有独立回收预算，保留投递次数并允许再次投递。
			return jdbc.update(update + "status = 'PENDING', next_retry_at = ?" + clear + where,
				toTimestamp(now), toTimestamp(staleBefore));
		}
		int limit = Math.max(1, maxLeaseRecoveries);
		// 计数赋值放在 CASE 后面，MySQL 从左到右计算 SET 表达式。
		return jdbc.update(update
			+ "status = CASE WHEN lease_recovery_count >= ? THEN 'DEAD' ELSE 'PENDING' END,"
			+ " last_error = CASE WHEN lease_recovery_count >= ? THEN ? ELSE last_error END,"
			+ " next_retry_at = ?, lease_recovery_count = lease_recovery_count + 1" + clear + where,
			limit - 1, limit - 1, "lease recoveries exhausted", toTimestamp(now), toTimestamp(staleBefore));
	}

	static OutboxEvent mapRow(ResultSet rs) throws SQLException {
		int retry = rs.getInt("retry_count");
		if (rs.wasNull()) {
			throw new IllegalArgumentException("missing retry_count");
		}
		String id = rs.getString("id");
		if (id == null || id.isBlank()) {
			throw new IllegalArgumentException("missing id");
		}
		return new OutboxEvent(
			id, rs.getString("topic"), emptyIfNull(rs.getString("tag")), emptyIfNull(rs.getString("aggregate_type")),
			emptyIfNull(rs.getString("aggregate_id")), emptyIfNull(rs.getString("tenant_id")),
			emptyIfNull(rs.getString("payload")), decodeHeaders(rs.getString("headers")),
			OutboxStatus.valueOf(rs.getString("status")), retry,
			Objects.requireNonNull(rs.getTimestamp("next_retry_at"), "missing next_retry_at").toInstant(),
			Objects.requireNonNull(rs.getTimestamp("created_at"), "missing created_at").toInstant(),
			emptyIfNull(rs.getString("last_error"))
		);
	}

	private static String emptyIfNull(String s) {
		return s == null ? "" : s;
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
			int idx = indexOfUnescapedEquals(line);
			if (idx > 0) {
				map.put(unescape(line.substring(0, idx)), unescape(line.substring(idx + 1)));
			}
		}
		return map;
	}

	private static int indexOfUnescapedEquals(String line) {
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '\\') {
				i++;
			} else if (c == '=') {
				return i;
			}
		}
		return -1;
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
