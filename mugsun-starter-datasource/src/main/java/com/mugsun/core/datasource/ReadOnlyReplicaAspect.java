package com.mugsun.core.datasource;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.io.EOFException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 声明式读写分离切面（{@link ReadOnly}）：默认顺序 {@link #ORDER}（排在多租户路由切面之后、事务拦截器之前）：
 * <ol>
 *   <li>未开启副本开关、未注册副本池或处于 {@link ReadOnlyContext#forcePrimary} 作用域时直通主库；</li>
 *   <li>当前租户启用了独立库/Schema（经 {@link TenantDataSourceResolver} SPI 解析）或外层已压栈非主库键
 *       （如 {@code tenant_*}）时绝不劫持到平台只读副本，防止跨租户串库；</li>
 *   <li>目标方法/类声明了非只读 {@link Transactional}（含 {@code jakarta.transaction.Transactional}）
 *       或当前处于可写活动事务时保持主库，防止写事务误落从库；</li>
 *   <li>按 {@link ReadReplicaHealthTracker} 过滤不健康或延迟超阈值的副本，全部不健康时无感回落主库；</li>
 *   <li>从库连接瞬断或停机时立即摘除副本并对幂等读请求执行单次降级重试主库。</li>
 * </ol>
 */
@Aspect
@Order(ReadOnlyReplicaAspect.ORDER)
public class ReadOnlyReplicaAspect {

	private static final Logger log = LoggerFactory.getLogger(ReadOnlyReplicaAspect.class);

	/** 切面执行顺序：排在 Order=0 的多租户切面之后、默认事务切面之前 */
	public static final int ORDER = 1;

	/** 默认主库数据源键 */
	public static final String DEFAULT_PRIMARY_KEY = ReadOnlyContext.DEFAULT_PRIMARY_KEY;

	/** 默认租户独立数据源键前缀 */
	public static final String TENANT_KEY_PREFIX = ReadOnlyContext.TENANT_KEY_PREFIX;

	private static final String JAKARTA_TRANSACTIONAL = "jakarta.transaction.Transactional";
	private static final int MAX_CAUSE_DEPTH = 16;

	/**
	 * 精准 {@code within(...)} 剪枝切点：在 AspectJ {@code ClassFilter} 阶段 O(1) 排除 Spring 及主流基础设施包，
	 * 避免冷启动对上千个框架 Bean 执行泛型反射，同时兼容任意业务包（含 {@code com.mugsun..*} 与第三方应用包）。
	 */
	static final String POINTCUT_EXPRESSION =
		"!within(org.springframework..*) && !within(java..*) && !within(jakarta..*) "
			+ "&& !within(org.apache..*) && !within(io.micrometer..*) && !within(io.opentelemetry..*) "
			+ "&& !within(com.fasterxml..*) && !within(tools.jackson..*) && !within(com.zaxxer..*) "
			+ "&& !within(com.mybatisflex..*) && !within(org.springdoc..*) && !within(com.alicp.jetcache..*) "
			+ "&& !within(cn.dev33..*) && !within(com.alibaba..*) && !within(io.github.resilience4j..*) "
			+ "&& !within(org.mybatis..*) && !within(org.flywaydb..*) && !within(io.netty..*) "
			+ "&& !within(reactor..*) && !within(org.hibernate..*) "
			+ "&& (@within(com.mugsun.core.datasource.ReadOnly) || @annotation(com.mugsun.core.datasource.ReadOnly))";

	private final DataSource dataSource;
	private final ReadReplicaProperties properties;
	private final TenantDataSourceResolver tenantResolver;
	private final ReadReplicaHealthTracker healthTracker;
	private final AtomicInteger roundRobin = new AtomicInteger(0);

	/**
	 * Spring 容器注入主构造器。
	 *
	 * @param dataSourceProvider     动态数据源提供器
	 * @param properties             读写分离配置
	 * @param tenantResolverProvider 可选租户数据源解析 SPI 提供器
	 * @param healthTrackerProvider  可选副本健康追踪器提供器
	 */
	@Autowired
	public ReadOnlyReplicaAspect(ObjectProvider<DataSource> dataSourceProvider,
								 ReadReplicaProperties properties,
								 ObjectProvider<TenantDataSourceResolver> tenantResolverProvider,
								 ObjectProvider<ReadReplicaHealthTracker> healthTrackerProvider) {
		this(properties != null && properties.isEnabled() && dataSourceProvider != null
				? dataSourceProvider.getIfAvailable() : null,
			properties,
			tenantResolverProvider == null ? null : tenantResolverProvider.getIfAvailable(),
			healthTrackerProvider == null ? null : healthTrackerProvider.getIfAvailable());
	}

	/**
	 * 直接参数构造器（便于编程式装配与单元测试）。
	 *
	 * @param dataSource     数据源实例（通常为 {@link FlexDataSource}）
	 * @param properties     读写分离配置
	 * @param tenantResolver 可选租户数据源解析器
	 * @param healthTracker  可选副本健康追踪器
	 */
	public ReadOnlyReplicaAspect(DataSource dataSource,
								 ReadReplicaProperties properties,
								 TenantDataSourceResolver tenantResolver,
								 ReadReplicaHealthTracker healthTracker) {
		this.dataSource = dataSource;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.tenantResolver = tenantResolver;
		this.healthTracker = healthTracker;
	}

	/** 声明式 {@link ReadOnly} 切点。 */
	@Pointcut(POINTCUT_EXPRESSION)
	public void readOnlyPointcut() {
	}

	/**
	 * 拦截标注 {@link ReadOnly} 的调用，按安全前提将查询路由至健康只读副本并在连接故障时降级主库重试。
	 *
	 * @param pjp 连接点
	 * @return 目标方法返回值
	 * @throws Throwable 目标方法抛出的异常
	 */
	@Around("readOnlyPointcut()")
	public Object route(ProceedingJoinPoint pjp) throws Throwable {
		Method specificMethod = resolveSpecificMethod(pjp);
		Class<?> targetClass = pjp.getTarget() == null ? null : pjp.getTarget().getClass();
		boolean writableTxDeclared = isWritableTransactionalDeclared(specificMethod, targetClass);
		ReadOnly annotation = resolveAnnotation(pjp, specificMethod, targetClass);
		String targetKey = selectReplicaKey(annotation == null ? "" : annotation.replica(), writableTxDeclared);
		if (targetKey == null) {
			return pjp.proceed();
		}
		boolean outerTxActive = TransactionSynchronizationManager.isActualTransactionActive();
		boolean replicaActive = true;
		String primaryKey = properties.resolvedPrimaryKey();
		DataSourceKey.use(targetKey);
		ReadOnlyContext.enterReadOnly(primaryKey, properties.getProtectedKeyPrefixes());
		try {
			return pjp.proceed();
		} catch (Throwable ex) {
			if (!outerTxActive && properties.isFallbackToPrimaryOnError() && isReplicaConnectionFailure(ex)) {
				if (healthTracker != null) {
					healthTracker.markUnhealthy(targetKey, ex.getClass().getSimpleName());
				}
				ReadOnlyContext.exitReadOnly();
				DataSourceKey.clear();
				replicaActive = false;
				log.warn("只读副本 {} 连接异常（{}），本次幂等读请求已无感降级重试主库",
					targetKey, ex.getClass().getSimpleName());
				return retryOnPrimary(pjp, primaryKey);
			}
			throw ex;
		} finally {
			if (replicaActive) {
				ReadOnlyContext.exitReadOnly();
				DataSourceKey.clear();
			}
		}
	}

	private Object retryOnPrimary(ProceedingJoinPoint pjp, String primaryKey) throws Throwable {
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Object result = ReadOnlyContext.forcePrimary(() -> {
			DataSourceKey.use(primaryKey);
			try {
				return pjp.proceed();
			} catch (Throwable t) {
				failure.set(t);
				return null;
			} finally {
				DataSourceKey.clear();
			}
		});
		if (failure.get() != null) {
			throw failure.get();
		}
		return result;
	}

	static boolean isReplicaConnectionFailure(Throwable ex) {
		Throwable cur = ex;
		for (int depth = 0; cur != null && depth < MAX_CAUSE_DEPTH; depth++) {
			if (cur instanceof CannotGetJdbcConnectionException
				|| cur instanceof DataAccessResourceFailureException
				|| cur instanceof SQLTransientConnectionException
				|| cur instanceof SQLNonTransientConnectionException
				|| cur instanceof SQLRecoverableException
				|| cur instanceof ConnectException
				|| cur instanceof SocketException
				|| cur instanceof SocketTimeoutException
				|| cur instanceof UnknownHostException
				|| cur instanceof EOFException) {
				return true;
			}
			if (cur instanceof SQLException sqlEx) {
				String state = sqlEx.getSQLState();
				if (state != null && (state.startsWith("08")
					|| "57P01".equals(state) || "57P02".equals(state) || "57P03".equals(state))) {
					return true;
				}
			}
			Throwable next = cur.getCause();
			if (next == cur) {
				break;
			}
			cur = next;
		}
		return false;
	}

	/** 解析本次应路由的只读副本键；不满足安全前提或无可用副本时返回 {@code null}（无感回落主库或当前源）。 */
	String selectReplicaKey(String requestedReplica) {
		return selectReplicaKey(requestedReplica, false);
	}

	String selectReplicaKey(String requestedReplica, boolean writableTxDeclared) {
		if (!properties.isEnabled() || ReadOnlyContext.isPrimaryForced()) {
			return null;
		}
		if (!(dataSource instanceof FlexDataSource flex)) {
			return null;
		}
		if (properties.isRespectTransaction()) {
			if (writableTxDeclared) {
				return null;
			}
			if (TransactionSynchronizationManager.isActualTransactionActive()
				&& !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
				return null;
			}
		}
		String primaryKey = properties.resolvedPrimaryKey();
		if (properties.isHonorTenantRoute()) {
			String currentKey = DataSourceKey.get();
			if (currentKey != null && !currentKey.isBlank() && !primaryKey.equals(currentKey)) {
				return null;
			}
			if (tenantResolver != null) {
				String currentTenant = TenantContextHolder.currentTenantId().orElse(null);
				if (!tenantResolver.isPrimaryDataSource(currentTenant)) {
					return null;
				}
			}
		}
		Map<String, DataSource> dsMap = flex.getDataSourceMap();
		if (dsMap == null || dsMap.isEmpty()) {
			return null;
		}
		if (requestedReplica != null && !requestedReplica.isBlank()) {
			String trimmed = requestedReplica.trim();
			if (properties.isProtectedKey(trimmed)) {
				return null;
			}
			return dsMap.containsKey(trimmed) && isReplicaHealthy(trimmed) ? trimmed : null;
		}
		List<String> available = new ArrayList<>();
		for (String key : properties.getKeys()) {
			if (key == null || key.isBlank()) {
				continue;
			}
			String trimmed = key.trim();
			if (properties.isProtectedKey(trimmed)) {
				continue;
			}
			if (dsMap.containsKey(trimmed) && isReplicaHealthy(trimmed)) {
				available.add(trimmed);
			}
		}
		if (available.isEmpty()) {
			return null;
		}
		int idx = Math.floorMod(roundRobin.getAndIncrement(), available.size());
		return available.get(idx);
	}

	private boolean isReplicaHealthy(String key) {
		return healthTracker == null || healthTracker.isHealthy(key);
	}

	private Method resolveSpecificMethod(ProceedingJoinPoint pjp) {
		if (!(pjp.getSignature() instanceof MethodSignature ms)) {
			return null;
		}
		Method method = ms.getMethod();
		Object target = pjp.getTarget();
		if (target == null || method == null) {
			return method;
		}
		return AopUtils.getMostSpecificMethod(method, target.getClass());
	}

	static boolean isWritableTransactionalDeclared(Method method, Class<?> targetClass) {
		return isWritableTransactionalDeclared(method, targetClass, JAKARTA_TRANSACTIONAL);
	}

	static boolean isWritableTransactionalDeclared(Method method, Class<?> targetClass, String extraTxAnnotationName) {
		if (method != null) {
			Transactional methodTx = AnnotatedElementUtils.findMergedAnnotation(method, Transactional.class);
			if (methodTx != null) {
				return !methodTx.readOnly();
			}
			if (hasAnnotationNamed(method, extraTxAnnotationName)) {
				return true;
			}
		}
		if (targetClass != null) {
			Transactional classTx = AnnotatedElementUtils.findMergedAnnotation(targetClass, Transactional.class);
			if (classTx != null) {
				return !classTx.readOnly();
			}
			if (hasAnnotationNamed(targetClass, extraTxAnnotationName)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasAnnotationNamed(AnnotatedElement element, String annotationName) {
		if (annotationName == null || annotationName.isBlank()) {
			return false;
		}
		for (Annotation ann : element.getAnnotations()) {
			if (annotationName.equals(ann.annotationType().getName())) {
				return true;
			}
		}
		return false;
	}

	private ReadOnly resolveAnnotation(ProceedingJoinPoint pjp, Method specificMethod, Class<?> targetClass) {
		if (specificMethod != null) {
			ReadOnly onSpecific = AnnotatedElementUtils.findMergedAnnotation(specificMethod, ReadOnly.class);
			if (onSpecific != null) {
				return onSpecific;
			}
		}
		if (pjp.getSignature() instanceof MethodSignature ms && ms.getMethod() != null) {
			ReadOnly onMethod = AnnotatedElementUtils.findMergedAnnotation(ms.getMethod(), ReadOnly.class);
			if (onMethod != null) {
				return onMethod;
			}
		}
		return targetClass == null ? null : AnnotatedElementUtils.findMergedAnnotation(targetClass, ReadOnly.class);
	}
}
