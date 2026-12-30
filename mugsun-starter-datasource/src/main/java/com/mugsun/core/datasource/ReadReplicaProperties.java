package com.mugsun.core.datasource;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 主从只读副本路由配置（前缀 {@code mugsun.datasource.read-replica}）：
 * 副本数据源按 MyBatis-Flex 标准在 {@code mybatis-flex.datasource.<key>} 声明，
 * 此处仅登记参与 {@link ReadOnly} 自动分流的副本键列表、写后即读粘滞窗口与主动健康探测参数。
 */
@ConfigurationProperties(prefix = "mugsun.datasource.read-replica")
public class ReadReplicaProperties {

	/** 是否开启 {@link ReadOnly} 自动路由至副本（默认关闭，零额外开销） */
	private boolean enabled = false;

	/** 默认主库数据源键（默认 {@code primary}） */
	private String primaryKey = ReadOnlyContext.DEFAULT_PRIMARY_KEY;

	/** 参与轮询的只读副本数据源键（须与 {@code mybatis-flex.datasource.*} 中的键一致） */
	private List<String> keys = new ArrayList<>();

	/** 受保护的数据源键前缀（默认 {@code tenant_}），受保护键绝不被读写分离劫持、切主库覆盖或改写池超时 */
	private List<String> protectedKeyPrefixes = new ArrayList<>(List.of(ReadOnlyContext.TENANT_KEY_PREFIX));

	/** 存在租户独立库或独立 Schema（外层已压栈非主库键或租户解析器返回非主库）时保持当前库不切副本 */
	private boolean honorTenantRoute = true;

	/** 存在非只读事务（注解声明或运行期活动事务）时保持主库，确保写后读一致性 */
	private boolean respectTransaction = true;

	/** 是否启用跨请求写后即读主库粘滞窗口（仅在 {@code enabled=true} 且 {@code writeStickyMs > 0} 时生效） */
	private boolean writeStickyEnabled = true;

	/** 写后即读主库粘滞窗口毫秒数（默认 2000ms；{@code <= 0} 关闭） */
	private long writeStickyMs = 2_000L;

	/** 写后即读粘滞存储键前缀（默认 {@code mugsun:rw:sticky:}） */
	private String writeStickyKeyPrefix = WriteStickyTracker.KEY_PREFIX;

	/** 当租户上下文为空时在粘滞键中使用的默认租户标识 */
	private String defaultTenantId = "000000";

	/** 写后即读过滤器默认跳过的技术端点路径前缀（支持应用按需覆写追加业务免粘滞路径） */
	private List<String> writeStickyExcludedPaths = new ArrayList<>(List.of("/actuator", "/ping"));

	/** 是否启用副本主动健康探测与复制延迟校验 */
	private boolean healthCheckEnabled = true;

	/** 副本健康探测周期毫秒数（默认 5000ms） */
	private long healthCheckIntervalMs = 5_000L;

	/** 连续探测失败达到该次数后自动摘除副本（默认 2 次） */
	private int healthFailureThreshold = 2;

	/** PostgreSQL 从库允许的最大复制延迟秒数（默认 5.0 秒；{@code <= 0} 表示不按延迟熔断） */
	private double maxReplicationLagSeconds = 5.0;

	/** 单次探测查询超时秒数（默认 2 秒） */
	private int healthValidationTimeoutSeconds = 2;

	/** 只读副本 HikariCP 建连超时上限毫秒数（默认 2000ms），避免从库停机时阻塞 30s 才摘除 */
	private long connectionTimeoutMs = 2_000L;

	/** 从库连接瞬断或停机时是否自动摘除副本并单次降级重试主库（仅限幂等 {@link ReadOnly} 读方法，默认开启） */
	private boolean fallbackToPrimaryOnError = true;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getPrimaryKey() {
		return primaryKey;
	}

	public void setPrimaryKey(String primaryKey) {
		this.primaryKey = primaryKey == null || primaryKey.isBlank()
			? ReadOnlyContext.DEFAULT_PRIMARY_KEY
			: primaryKey.trim();
	}

	/** 返回规范化后的主库键（保证非空非空白）。 */
	public String resolvedPrimaryKey() {
		return primaryKey == null || primaryKey.isBlank()
			? ReadOnlyContext.DEFAULT_PRIMARY_KEY
			: primaryKey.trim();
	}

	public List<String> getKeys() {
		return keys;
	}

	public void setKeys(List<String> keys) {
		this.keys = keys == null ? new ArrayList<>() : new ArrayList<>(keys);
	}

	public List<String> getProtectedKeyPrefixes() {
		return protectedKeyPrefixes;
	}

	public void setProtectedKeyPrefixes(List<String> protectedKeyPrefixes) {
		this.protectedKeyPrefixes = protectedKeyPrefixes == null
			? new ArrayList<>()
			: new ArrayList<>(protectedKeyPrefixes);
	}

	/**
	 * 判断给定数据源键是否属于受保护键（主库键或命中任一受保护前缀，默认包含 {@code tenant_*}）。
	 *
	 * @param key 数据源键
	 * @return {@code true} 表示受保护
	 */
	public boolean isProtectedKey(String key) {
		if (key == null || key.isBlank()) {
			return false;
		}
		String trimmed = key.trim();
		if (resolvedPrimaryKey().equals(trimmed)) {
			return true;
		}
		for (String prefix : protectedKeyPrefixes) {
			if (prefix != null && !prefix.isBlank() && trimmed.startsWith(prefix.trim())) {
				return true;
			}
		}
		return false;
	}

	public boolean isHonorTenantRoute() {
		return honorTenantRoute;
	}

	public void setHonorTenantRoute(boolean honorTenantRoute) {
		this.honorTenantRoute = honorTenantRoute;
	}

	public boolean isRespectTransaction() {
		return respectTransaction;
	}

	public void setRespectTransaction(boolean respectTransaction) {
		this.respectTransaction = respectTransaction;
	}

	public boolean isWriteStickyEnabled() {
		return writeStickyEnabled;
	}

	public void setWriteStickyEnabled(boolean writeStickyEnabled) {
		this.writeStickyEnabled = writeStickyEnabled;
	}

	public long getWriteStickyMs() {
		return writeStickyMs;
	}

	public void setWriteStickyMs(long writeStickyMs) {
		this.writeStickyMs = writeStickyMs;
	}

	/** 当前是否满足写后即读粘滞生效条件（总开关开启、粘滞开启且窗口大于 0）。 */
	public boolean isWriteStickyEffective() {
		return enabled && writeStickyEnabled && writeStickyMs > 0;
	}

	public String getWriteStickyKeyPrefix() {
		return writeStickyKeyPrefix;
	}

	public void setWriteStickyKeyPrefix(String writeStickyKeyPrefix) {
		this.writeStickyKeyPrefix = writeStickyKeyPrefix == null || writeStickyKeyPrefix.isBlank()
			? WriteStickyTracker.KEY_PREFIX
			: writeStickyKeyPrefix.trim();
	}

	public String getDefaultTenantId() {
		return defaultTenantId;
	}

	public void setDefaultTenantId(String defaultTenantId) {
		this.defaultTenantId = defaultTenantId == null || defaultTenantId.isBlank()
			? "000000"
			: defaultTenantId.trim();
	}

	public List<String> getWriteStickyExcludedPaths() {
		return writeStickyExcludedPaths;
	}

	public void setWriteStickyExcludedPaths(List<String> writeStickyExcludedPaths) {
		this.writeStickyExcludedPaths = writeStickyExcludedPaths == null
			? new ArrayList<>()
			: new ArrayList<>(writeStickyExcludedPaths);
	}

	public boolean isHealthCheckEnabled() {
		return healthCheckEnabled;
	}

	public void setHealthCheckEnabled(boolean healthCheckEnabled) {
		this.healthCheckEnabled = healthCheckEnabled;
	}

	public long getHealthCheckIntervalMs() {
		return healthCheckIntervalMs;
	}

	public void setHealthCheckIntervalMs(long healthCheckIntervalMs) {
		this.healthCheckIntervalMs = healthCheckIntervalMs;
	}

	public int getHealthFailureThreshold() {
		return healthFailureThreshold;
	}

	public void setHealthFailureThreshold(int healthFailureThreshold) {
		this.healthFailureThreshold = healthFailureThreshold;
	}

	public double getMaxReplicationLagSeconds() {
		return maxReplicationLagSeconds;
	}

	public void setMaxReplicationLagSeconds(double maxReplicationLagSeconds) {
		this.maxReplicationLagSeconds = maxReplicationLagSeconds;
	}

	public int getHealthValidationTimeoutSeconds() {
		return healthValidationTimeoutSeconds;
	}

	public void setHealthValidationTimeoutSeconds(int healthValidationTimeoutSeconds) {
		this.healthValidationTimeoutSeconds = healthValidationTimeoutSeconds;
	}

	public long getConnectionTimeoutMs() {
		return connectionTimeoutMs;
	}

	public void setConnectionTimeoutMs(long connectionTimeoutMs) {
		this.connectionTimeoutMs = connectionTimeoutMs;
	}

	public boolean isFallbackToPrimaryOnError() {
		return fallbackToPrimaryOnError;
	}

	public void setFallbackToPrimaryOnError(boolean fallbackToPrimaryOnError) {
		this.fallbackToPrimaryOnError = fallbackToPrimaryOnError;
	}
}
