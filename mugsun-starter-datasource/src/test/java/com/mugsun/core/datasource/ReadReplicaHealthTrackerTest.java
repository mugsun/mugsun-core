package com.mugsun.core.datasource;

import com.mybatisflex.core.datasource.FlexDataSource;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RW-V4 只读副本主动探活、复制延迟熔断与 2s 池超时收紧 TDD 单测")
class ReadReplicaHealthTrackerTest {

	private DataSource mockReplicaDataSource(String productName, AtomicBoolean reachable,
											 AtomicBoolean inRecovery, AtomicReference<Double> lagSec) throws Exception {
		DataSource ds = mock(DataSource.class);
		when(ds.getConnection()).thenAnswer(inv -> {
			if (!reachable.get()) {
				throw new SQLException("connection refused");
			}
			Connection conn = mock(Connection.class);
			DatabaseMetaData meta = mock(DatabaseMetaData.class);
			when(meta.getDatabaseProductName()).thenReturn(productName);
			when(conn.getMetaData()).thenReturn(meta);
			Statement stmt = mock(Statement.class);
			when(conn.createStatement()).thenReturn(stmt);
			when(stmt.executeQuery(anyString())).thenAnswer(qInv -> {
				String sql = qInv.getArgument(0, String.class);
				ResultSet rs = mock(ResultSet.class);
				if (sql.contains("pg_is_in_recovery")) {
					when(rs.next()).thenReturn(true);
					when(rs.getBoolean(1)).thenReturn(inRecovery.get());
					when(rs.getDouble(2)).thenReturn(lagSec.get());
				} else {
					when(rs.next()).thenReturn(true);
					when(rs.getInt(1)).thenReturn(1);
				}
				return rs;
			});
			return conn;
		});
		return ds;
	}

	@Test
	@DisplayName("连续失败达到阈值自动摘除，PG 延迟超阈熔断，全部不健康回落主库，恢复后自动回切，并上报指标")
	void evictsAfterConsecutiveFailuresFallsBackToPrimaryAndRecoversWithMetrics() throws Exception {
		AtomicBoolean r1Reachable = new AtomicBoolean(true);
		AtomicBoolean r2Reachable = new AtomicBoolean(true);
		AtomicBoolean r1Recovery = new AtomicBoolean(true);
		AtomicBoolean r2Recovery = new AtomicBoolean(true);
		AtomicReference<Double> r1Lag = new AtomicReference<>(0.2);
		AtomicReference<Double> r2Lag = new AtomicReference<>(0.4);

		DataSource primary = mock(DataSource.class);
		DataSource r1 = mockReplicaDataSource("PostgreSQL", r1Reachable, r1Recovery, r1Lag);
		DataSource r2 = mockReplicaDataSource("PostgreSQL", r2Reachable, r2Recovery, r2Lag);

		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", primary);
		dsMap.put("replica1", r1);
		dsMap.put("replica2", r2);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1", "replica2"));
		props.setHealthCheckEnabled(true);
		props.setHealthFailureThreshold(2);
		props.setMaxReplicationLagSeconds(5.0);

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		ReplicaMetricsRegistrar registrar = (key, healthySupplier, lagSupplier) -> {
			Gauge.builder(ReadReplicaHealthTracker.METRIC_HEALTHY, healthySupplier, s -> s.getAsBoolean() ? 1.0 : 0.0)
				.tag("key", key)
				.strongReference(true)
				.register(registry);
			Gauge.builder(ReadReplicaHealthTracker.METRIC_LAG_SECONDS, lagSupplier, java.util.function.DoubleSupplier::getAsDouble)
				.tag("key", key)
				.strongReference(true)
				.register(registry);
		};
		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, registrar);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, tracker);

		// 初始探测：均健康
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();
		assertThat(tracker.isHealthy("replica2")).isTrue();
		Gauge g1 = registry.find(ReadReplicaHealthTracker.METRIC_HEALTHY).tag("key", "replica1").gauge();
		Gauge lag1 = registry.find(ReadReplicaHealthTracker.METRIC_LAG_SECONDS).tag("key", "replica1").gauge();
		assertThat(g1).isNotNull();
		assertThat(g1.value()).isEqualTo(1.0);
		assertThat(lag1).isNotNull();
		assertThat(lag1.value()).isEqualTo(0.2);

		// replica1 失败 1 次未达阈值 2，保持健康
		r1Reachable.set(false);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();

		// replica1 连续失败 2 次自动摘除
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isFalse();
		assertThat(g1.value()).isEqualTo(0.0);
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica2");
		assertThat(aspect.selectReplicaKey("replica1")).isNull();

		// replica2 复制延迟超阈值 12.5s 连续 2 次自动摘除，全部不健康回落主库
		r2Lag.set(12.5);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica2")).isTrue();
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica2")).isFalse();
		assertThat(tracker.lagSeconds("replica2")).isEqualTo(12.5);
		assertThat(aspect.selectReplicaKey("")).isNull();

		// replica1 恢复在线，单次成功探测自动回切
		r1Reachable.set(true);
		r1Lag.set(0.1);
		tracker.probeAll();
		assertThat(tracker.isHealthy("replica1")).isTrue();
		assertThat(g1.value()).isEqualTo(1.0);
		assertThat(lag1.value()).isEqualTo(0.1);
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica1");
	}

	@Test
	@DisplayName("Oracle / DM 方言自动使用 SELECT 1 FROM DUAL 探活")
	void oracleAndDmUseSelectOneFromDual() throws Exception {
		DataSource dmDs = mock(DataSource.class);
		Connection conn = mock(Connection.class);
		DatabaseMetaData meta = mock(DatabaseMetaData.class);
		Statement stmt = mock(Statement.class);
		ResultSet rs = mock(ResultSet.class);
		when(dmDs.getConnection()).thenReturn(conn);
		when(conn.getMetaData()).thenReturn(meta);
		when(meta.getDatabaseProductName()).thenReturn("DM DBMS");
		when(conn.createStatement()).thenReturn(stmt);
		when(stmt.executeQuery("SELECT 1 FROM DUAL")).thenReturn(rs);
		when(rs.next()).thenReturn(true);

		Map<String, DataSource> dsMap = Map.of("primary", mock(DataSource.class), "dm_replica", dmDs);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("dm_replica"));
		props.setHealthCheckEnabled(true);

		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, null);
		tracker.probeAll();

		verify(stmt).executeQuery("SELECT 1 FROM DUAL");
		assertThat(tracker.isHealthy("dm_replica")).isTrue();
	}

	@Test
	@DisplayName("收紧只读副本 HikariDataSource 建连超时至 2000ms，绝不触碰 primary 主库与 tenant_* 租户独立库")
	void tightensReplicaHikariTimeoutWithoutTouchingPrimaryOrTenantPools() {
		HikariDataSource primary = new HikariDataSource();
		HikariDataSource tenantPool = new HikariDataSource();
		HikariDataSource replica = new HikariDataSource();
		assertThat(primary.getConnectionTimeout()).isEqualTo(30_000L);
		assertThat(tenantPool.getConnectionTimeout()).isEqualTo(30_000L);
		assertThat(replica.getConnectionTimeout()).isEqualTo(30_000L);

		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put("primary", primary);
		dsMap.put("tenant_acme", tenantPool);
		dsMap.put("replica1", replica);
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("primary", "tenant_acme", "replica1"));
		props.setHealthCheckEnabled(true);

		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, null);
		tracker.configureReplicaPoolTimeouts();

		assertThat(replica.getConnectionTimeout()).isEqualTo(2_000L);
		assertThat(replica.getValidationTimeout()).isLessThanOrEqualTo(2_000L);
		assertThat(primary.getConnectionTimeout()).isEqualTo(30_000L);
		assertThat(tenantPool.getConnectionTimeout()).isEqualTo(30_000L);
	}

	@Test
	@DisplayName("关闭副本开关时 SmartLifecycle.start 不启动后台线程；开启时支持安全启停")
	void smartLifecycleRespectsEnabledFlag() {
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(Map.of());

		ReadReplicaProperties disabledProps = new ReadReplicaProperties();
		disabledProps.setEnabled(false);
		ReadReplicaHealthTracker disabledTracker = new ReadReplicaHealthTracker(flex, disabledProps, null);
		disabledTracker.start();
		assertThat(disabledTracker.isRunning()).isFalse();

		ReadReplicaProperties enabledProps = new ReadReplicaProperties();
		enabledProps.setEnabled(true);
		enabledProps.setHealthCheckIntervalMs(60_000L);
		try (ReadReplicaHealthTracker enabledTracker = new ReadReplicaHealthTracker(flex, enabledProps, null)) {
			enabledTracker.start();
			assertThat(enabledTracker.isRunning()).isTrue();
			enabledTracker.stop();
			assertThat(enabledTracker.isRunning()).isFalse();
		}
	}
}
