package com.mugsun.core.datasource;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.AspectJExpressionPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("声明式 @ReadOnly 读写分离切面 TDD 单测（RW-V1/V2/降级重试/切点边界）")
class ReadOnlyReplicaAspectTest {

	@AfterEach
	void cleanup() {
		while (DataSourceKey.get() != null) {
			DataSourceKey.clear();
		}
		TenantContextHolder.clear();
		TransactionSynchronizationManager.setActualTransactionActive(false);
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
	}

	static class SampleService {
		@ReadOnly
		public String queryDefault() {
			return "ok";
		}

		@ReadOnly(replica = "analytics")
		public String queryNamed() {
			return "analytics";
		}

		@ReadOnly(replica = "tenant_acme")
		public String queryProtectedTenantKey() {
			return "tenant";
		}
	}

	@ReadOnly(replica = "analytics")
	static class ClassAnnotatedService {
		public String queryClassLevel() {
			return "ok";
		}

		@Transactional
		public String writeInsideReadOnlyClass() {
			return "write";
		}
	}

	static class TransactionalConflictService {
		@ReadOnly
		@Transactional
		public String readOnlyWithWriteTx() {
			return "write";
		}

		@ReadOnly
		@Transactional(readOnly = true)
		public String readOnlyWithReadOnlyTx() {
			return "read";
		}
	}

	@Transactional
	static class ClassWritableTxService {
		@ReadOnly
		public String readInsideClassWriteTx() {
			return "write";
		}

		@ReadOnly
		@Transactional(readOnly = true)
		public String readOverrideWithReadOnlyTx() {
			return "read";
		}
	}

	@Transactional(readOnly = true)
	static class ClassReadOnlyTxService {
		@ReadOnly
		public String readInsideClassReadOnlyTx() {
			return "read";
		}
	}

	@Retention(RetentionPolicy.RUNTIME)
	@interface ExtraTxMarker {
	}

	static class ExtraTxMethodService {
		@ExtraTxMarker
		public String writeMethod() {
			return "write";
		}
	}

	@ExtraTxMarker
	static class ExtraTxClassService {
		public String writeClass() {
			return "write";
		}
	}

	interface PlainQueryApi {
		String query();
	}

	static class AnalyticsQueryImpl implements PlainQueryApi {
		@Override
		@ReadOnly(replica = "analytics")
		public String query() {
			return "analytics";
		}
	}

	private FlexDataSource flexWithReplicas(String... replicas) {
		Map<String, DataSource> dsMap = new LinkedHashMap<>();
		dsMap.put(ReadOnlyReplicaAspect.DEFAULT_PRIMARY_KEY, mock(DataSource.class));
		for (String r : replicas) {
			dsMap.put(r, mock(DataSource.class));
		}
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);
		return flex;
	}

	private ProceedingJoinPoint joinPointFor(Object target, String methodName, Runnable body) throws Throwable {
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		Method m = target.getClass().getMethod(methodName);
		when(sig.getMethod()).thenReturn(m);
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getTarget()).thenReturn(target);
		when(pjp.proceed()).thenAnswer(inv -> {
			body.run();
			return "ok";
		});
		return pjp;
	}

	private ProceedingJoinPoint joinPoint(String methodName, Runnable body) throws Throwable {
		return joinPointFor(new SampleService(), methodName, body);
	}

	@Test
	@DisplayName("默认关闭或未配置副本时无感回落主库，不压栈 DataSourceKey")
	void disabledOrEmptyFallsBackToPrimary() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(false);
		props.setKeys(List.of("replica1"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, null);
		AtomicReference<String> seenKey = new AtomicReference<>();
		Object ret = aspect.route(joinPoint("queryDefault", () -> seenKey.set(DataSourceKey.get())));

		assertThat(ret).isEqualTo("ok");
		assertThat(seenKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();

		ReadReplicaProperties enabledProps = new ReadReplicaProperties();
		enabledProps.setEnabled(true);
		enabledProps.setKeys(List.of("replica1"));
		assertThat(new ReadOnlyReplicaAspect(mock(DataSource.class), enabledProps, null, null).selectReplicaKey("")).isNull();

		FlexDataSource emptyFlex = mock(FlexDataSource.class);
		when(emptyFlex.getDataSourceMap()).thenReturn(Map.of());
		assertThat(new ReadOnlyReplicaAspect(emptyFlex, enabledProps, null, null).selectReplicaKey("")).isNull();
	}

	@Test
	@DisplayName("开启副本后按轮询均衡路由到已注册副本，并在成功及异常时精确弹栈")
	void enabledRoutesRoundRobinAndRestoresOnSuccessAndError() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "replica2");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1", "missing_replica", "replica2"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, null);
		AtomicReference<String> k1 = new AtomicReference<>();
		AtomicReference<String> k2 = new AtomicReference<>();
		AtomicReference<String> k3 = new AtomicReference<>();
		AtomicReference<Boolean> activeInside = new AtomicReference<>(false);

		aspect.route(joinPoint("queryDefault", () -> {
			k1.set(DataSourceKey.get());
			activeInside.set(ReadOnlyContext.isReadOnlyActive());
		}));
		aspect.route(joinPoint("queryDefault", () -> k2.set(DataSourceKey.get())));
		aspect.route(joinPoint("queryDefault", () -> k3.set(DataSourceKey.get())));

		assertThat(k1.get()).isEqualTo("replica1");
		assertThat(k2.get()).isEqualTo("replica2");
		assertThat(k3.get()).isEqualTo("replica1");
		assertThat(activeInside.get()).isTrue();
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();

		assertThatThrownBy(() -> aspect.route(joinPoint("queryDefault", () -> {
			throw new IllegalStateException("boom");
		}))).isInstanceOf(IllegalStateException.class);
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
	}

	@Test
	@DisplayName("@ReadOnly(replica=...) 定向命中指定副本，且绝不允许将受保护前缀 tenant_* 或 primary 误选作副本")
	void namedReplicaRoutesAndProtectsTenantPrefix() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics", "tenant_acme");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("primary", "tenant_acme", "replica1"));

		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, null);
		AtomicReference<String> seenNamed = new AtomicReference<>();
		aspect.route(joinPoint("queryNamed", () -> seenNamed.set(DataSourceKey.get())));
		assertThat(seenNamed.get()).isEqualTo("analytics");

		// 即使误配在 keys 里，轮询也会跳过 primary 和 tenant_*，只选 replica1
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica1");
		assertThat(aspect.selectReplicaKey("")).isEqualTo("replica1");

		// 即使显式 @ReadOnly(replica="tenant_acme") 也被受保护前缀拦截
		AtomicReference<String> seenProtected = new AtomicReference<>();
		aspect.route(joinPoint("queryProtectedTenantKey", () -> seenProtected.set(DataSourceKey.get())));
		assertThat(seenProtected.get()).isNull();
	}

	@Test
	@DisplayName("SPI 租户数据源解析器与外层 tenant_* 压栈：绝不劫持租户独立库流量至平台副本")
	void honorsTenantDataSourceResolverSpiAndOuterTenantKey() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "tenant_acme");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));

		TenantDataSourceResolver resolver = tenantId -> !"acme".equals(tenantId);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, resolver, null);

		// 1) 外层已压栈 tenant_acme
		DataSourceKey.use("tenant_acme");
		AtomicReference<String> seen1 = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> seen1.set(DataSourceKey.get())));
		assertThat(seen1.get()).isEqualTo("tenant_acme");
		DataSourceKey.clear();

		// 2) TenantContextHolder 当前租户在 SPI 中解析为独立库
		TenantContextHolder.run("acme", () -> {
			try {
				AtomicReference<String> seen2 = new AtomicReference<>();
				aspect.route(joinPoint("queryDefault", () -> seen2.set(DataSourceKey.get())));
				assertThat(seen2.get()).isNull();
			} catch (Throwable e) {
				throw new RuntimeException(e);
			}
		});

		// 3) 共享主库租户正常路由至副本
		TenantContextHolder.run("000000", () -> {
			try {
				AtomicReference<String> seen3 = new AtomicReference<>();
				aspect.route(joinPoint("queryDefault", () -> seen3.set(DataSourceKey.get())));
				assertThat(seen3.get()).isEqualTo("replica1");
			} catch (Throwable e) {
				throw new RuntimeException(e);
			}
		});
	}

	@Test
	@DisplayName("RW-V1: @ReadOnly 内嵌套 forcePrimary() 切回 primary 并精确恢复副本键，且绝不误清 tenant_* 键")
	void nestedForcePrimarySwitchesToPrimaryRestoresReplicaAndProtectsTenantKey() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "tenant_acme");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, null);

		AtomicReference<String> beforeForce = new AtomicReference<>();
		AtomicReference<String> insideForce = new AtomicReference<>();
		AtomicReference<String> insideNestedForce = new AtomicReference<>();
		AtomicReference<String> insideNestedReadOnly = new AtomicReference<>();
		AtomicReference<String> afterForce = new AtomicReference<>();
		AtomicReference<String> insideTenantForce = new AtomicReference<>();
		AtomicReference<String> afterTenantForce = new AtomicReference<>();

		aspect.route(joinPoint("queryDefault", () -> {
			beforeForce.set(DataSourceKey.get());
			ReadOnlyContext.forcePrimary(() -> {
				insideForce.set(DataSourceKey.get());
				ReadOnlyContext.forcePrimary(() -> insideNestedForce.set(DataSourceKey.get()));
				try {
					aspect.route(joinPoint("queryDefault", () -> insideNestedReadOnly.set(DataSourceKey.get())));
				} catch (Throwable e) {
					throw new RuntimeException(e);
				}
			});
			afterForce.set(DataSourceKey.get());

			DataSourceKey.use("tenant_acme");
			try {
				ReadOnlyContext.forcePrimary(() -> insideTenantForce.set(DataSourceKey.get()));
				afterTenantForce.set(DataSourceKey.get());
			} finally {
				DataSourceKey.clear();
			}
		}));

		assertThat(beforeForce.get()).isEqualTo("replica1");
		assertThat(insideForce.get()).isEqualTo(ReadOnlyReplicaAspect.DEFAULT_PRIMARY_KEY);
		assertThat(insideNestedForce.get()).isEqualTo(ReadOnlyReplicaAspect.DEFAULT_PRIMARY_KEY);
		assertThat(insideNestedReadOnly.get()).isEqualTo(ReadOnlyReplicaAspect.DEFAULT_PRIMARY_KEY);
		assertThat(afterForce.get()).isEqualTo("replica1");
		assertThat(insideTenantForce.get()).isEqualTo("tenant_acme");
		assertThat(afterTenantForce.get()).isEqualTo("tenant_acme");
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();
	}

	@Test
	@DisplayName("RW-V2: 可写 @Transactional（方法/类/扩展注解/运行期活动事务）绝不落从库；@Transactional(readOnly=true) 允许落从库")
	void writableTransactionalNeverRoutesToReplicaWhileReadOnlyTxAllowsReplica() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, null);

		// 1) 同方法 @ReadOnly + @Transactional -> 主库
		AtomicReference<String> seen1 = new AtomicReference<>();
		aspect.route(joinPointFor(new TransactionalConflictService(), "readOnlyWithWriteTx",
			() -> seen1.set(DataSourceKey.get())));
		assertThat(seen1.get()).isNull();

		// 2) 类级 @ReadOnly + 方法级 @Transactional -> 主库
		AtomicReference<String> seen2 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassAnnotatedService(), "writeInsideReadOnlyClass",
			() -> seen2.set(DataSourceKey.get())));
		assertThat(seen2.get()).isNull();

		// 3) 类级 @Transactional + 方法级 @ReadOnly -> 主库
		AtomicReference<String> seen3 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassWritableTxService(), "readInsideClassWriteTx",
			() -> seen3.set(DataSourceKey.get())));
		assertThat(seen3.get()).isNull();

		// 4) 显式 @Transactional(readOnly=true) -> 从库
		AtomicReference<String> seen4 = new AtomicReference<>();
		aspect.route(joinPointFor(new TransactionalConflictService(), "readOnlyWithReadOnlyTx",
			() -> seen4.set(DataSourceKey.get())));
		assertThat(seen4.get()).isEqualTo("replica1");

		// 5) 类级可写 @Transactional 但方法覆写 @Transactional(readOnly=true) -> 从库
		AtomicReference<String> seen5 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassWritableTxService(), "readOverrideWithReadOnlyTx",
			() -> seen5.set(DataSourceKey.get())));
		assertThat(seen5.get()).isEqualTo("replica1");

		// 6) 类级 @Transactional(readOnly=true) -> 从库
		AtomicReference<String> seen6 = new AtomicReference<>();
		aspect.route(joinPointFor(new ClassReadOnlyTxService(), "readInsideClassReadOnlyTx",
			() -> seen6.set(DataSourceKey.get())));
		assertThat(seen6.get()).isEqualTo("replica1");

		// 7) 运行期活动写事务 -> 主库；只读事务 -> 从库
		TransactionSynchronizationManager.setActualTransactionActive(true);
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
		AtomicReference<String> activeWrite = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> activeWrite.set(DataSourceKey.get())));
		assertThat(activeWrite.get()).isNull();

		TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
		AtomicReference<String> activeRead = new AtomicReference<>();
		aspect.route(joinPoint("queryDefault", () -> activeRead.set(DataSourceKey.get())));
		assertThat(activeRead.get()).isEqualTo("replica1");

		// 8) 扩展事务注解（如 jakarta.transaction.Transactional）识别为可写事务
		String markerName = ExtraTxMarker.class.getName();
		assertThat(ReadOnlyReplicaAspect.isWritableTransactionalDeclared(
			ExtraTxMethodService.class.getMethod("writeMethod"), ExtraTxMethodService.class, markerName)).isTrue();
		assertThat(ReadOnlyReplicaAspect.isWritableTransactionalDeclared(
			ExtraTxClassService.class.getMethod("writeClass"), ExtraTxClassService.class, markerName)).isTrue();
	}

	@Test
	@DisplayName("从库突发断连立即摘除并单次降级重试主库（0 报错）；业务异常不误重试；主库重试失败原样透传")
	void replicaConnectionFailureMarksUnhealthyAndRetriesOnceOnPrimary() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		props.setHealthCheckEnabled(true);
		props.setHealthFailureThreshold(2);

		ReadReplicaHealthTracker tracker = new ReadReplicaHealthTracker(flex, props, null);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(flex, props, null, tracker);

		List<String> attemptedKeys = new ArrayList<>();
		ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
		MethodSignature sig = mock(MethodSignature.class);
		when(sig.getMethod()).thenReturn(SampleService.class.getMethod("queryDefault"));
		when(pjp.getSignature()).thenReturn(sig);
		when(pjp.getTarget()).thenReturn(new SampleService());
		when(pjp.proceed()).thenAnswer(inv -> {
			String key = DataSourceKey.get();
			attemptedKeys.add(key);
			if ("replica1".equals(key)) {
				throw new RuntimeException("wrapped", new SQLTransientConnectionException("Hikari timed out", "08006"));
			}
			return "primary-ok";
		});

		assertThat(aspect.route(pjp)).isEqualTo("primary-ok");
		assertThat(attemptedKeys).containsExactly("replica1", ReadOnlyReplicaAspect.DEFAULT_PRIMARY_KEY);
		assertThat(tracker.isHealthy("replica1")).isFalse();
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();

		// 业务异常绝不误重试也不误摘除
		ReadReplicaHealthTracker tracker2 = new ReadReplicaHealthTracker(flex, props, null);
		ReadOnlyReplicaAspect aspect2 = new ReadOnlyReplicaAspect(flex, props, null, tracker2);
		AtomicInteger bizCalls = new AtomicInteger(0);
		assertThatThrownBy(() -> aspect2.route(joinPoint("queryDefault", () -> {
			bizCalls.incrementAndGet();
			throw new IllegalStateException("business-error");
		}))).isInstanceOf(IllegalStateException.class);
		assertThat(bizCalls.get()).isEqualTo(1);
		assertThat(tracker2.isHealthy("replica1")).isTrue();

		// 主库重试自身失败时原样透传且彻底清理上下文
		ProceedingJoinPoint retryFailPjp = mock(ProceedingJoinPoint.class);
		MethodSignature retryFailSig = mock(MethodSignature.class);
		when(retryFailSig.getMethod()).thenReturn(SampleService.class.getMethod("queryDefault"));
		when(retryFailPjp.getSignature()).thenReturn(retryFailSig);
		when(retryFailPjp.getTarget()).thenReturn(new SampleService());
		when(retryFailPjp.proceed()).thenAnswer(inv -> {
			if ("replica1".equals(DataSourceKey.get())) {
				throw new SQLTransientConnectionException("replica down", "08006");
			}
			throw new IllegalStateException("primary-also-failed");
		});
		assertThatThrownBy(() -> aspect.route(retryFailPjp))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("primary-also-failed");
		assertThat(DataSourceKey.get()).isNull();
		assertThat(ReadOnlyContext.isReadOnlyActive()).isFalse();
		assertThat(ReadOnlyContext.isPrimaryForced()).isFalse();

		// SQLState 分级与 cause 深度边界（15 命中 / 16 截断）
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new SQLException("broken", "08001"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new SQLException("admin", "57P01"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new SQLException("crash", "57P02"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new SQLException("starting", "57P03"))).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new SQLException("syntax", "42601"))).isFalse();

		Throwable at15 = new ConnectException("conn-refused");
		for (int i = 0; i < 15; i++) {
			at15 = new RuntimeException("wrap-" + i, at15);
		}
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(at15)).isTrue();
		assertThat(ReadOnlyReplicaAspect.isReplicaConnectionFailure(new RuntimeException("wrap-16", at15))).isFalse();
	}

	@Test
	@DisplayName("接口方法无注解、实现类标注 @ReadOnly 时解析实现类注解；ObjectProvider 构造与精准 within 切点过滤 Spring 框架类")
	@SuppressWarnings("unchecked")
	void specificMethodResolutionObjectProviderAndPointcutFilter() throws Throwable {
		FlexDataSource flex = flexWithReplicas("replica1", "analytics");
		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));

		ObjectProvider<DataSource> dsProvider = mock(ObjectProvider.class);
		when(dsProvider.getIfAvailable()).thenReturn(flex);
		ReadOnlyReplicaAspect aspect = new ReadOnlyReplicaAspect(dsProvider, props, null, null);

		ProceedingJoinPoint ifacePjp = mock(ProceedingJoinPoint.class);
		MethodSignature ifaceSig = mock(MethodSignature.class);
		when(ifaceSig.getMethod()).thenReturn(PlainQueryApi.class.getMethod("query"));
		when(ifacePjp.getSignature()).thenReturn(ifaceSig);
		when(ifacePjp.getTarget()).thenReturn(new AnalyticsQueryImpl());
		AtomicReference<String> seenImpl = new AtomicReference<>();
		when(ifacePjp.proceed()).thenAnswer(inv -> {
			seenImpl.set(DataSourceKey.get());
			return "ok";
		});
		assertThat(aspect.route(ifacePjp)).isEqualTo("ok");
		assertThat(seenImpl.get()).isEqualTo("analytics");

		// 切点 ClassFilter 必须通过 !within(...) 快速剪枝 Spring/三方基础类，同时匹配业务类与外部包类
		AspectJExpressionPointcut pointcut = new AspectJExpressionPointcut();
		pointcut.setExpression(ReadOnlyReplicaAspect.POINTCUT_EXPRESSION);
		assertThat(pointcut.getClassFilter().matches(JdbcTemplate.class)).isFalse();
		assertThat(pointcut.getClassFilter().matches(SampleService.class)).isTrue();
		assertThat(pointcut.matches(SampleService.class.getMethod("queryDefault"), SampleService.class)).isTrue();
	}
}
