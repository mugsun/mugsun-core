package com.mugsun.core.lock.aspect;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mugsun.core.lock.annotation.DistributedLock;
import com.mugsun.core.lock.client.LocalLockClient;
import com.mugsun.core.lock.client.LockClient;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.SavepointManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

class DistributedLockTransactionOrderingTest {

	private static final Duration WAIT = Duration.ZERO;
	private static final Duration LEASE = Duration.ofMinutes(1);
	private final Logger logger = (Logger) LoggerFactory.getLogger(LockTemplate.class);
	private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
	private AnnotationConfigApplicationContext context;
	private List<String> events;
	private LockTemplate locks;
	private TransactionTemplate transactions;

	@BeforeEach
	void setUp() {
		context = new AnnotationConfigApplicationContext(Config.class);
		events = context.getBean(RecordingLockClient.class).events;
		locks = context.getBean(LockTemplate.class);
		transactions = new TransactionTemplate(context.getBean(RecordingTransactionManager.class));
		appender.start();
		logger.addAppender(appender);
	}

	@AfterEach
	void tearDown() {
		logger.detachAppender(appender);
		appender.stop();
		context.close();
	}

	@Test
	void lockWrapsCommit() {
		context.getBean(Service.class).commit();
		assertThat(events).containsExactly("lock:acquire", "tx:begin", "business", "tx:commit", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void lockWrapsRollback() {
		assertThatThrownBy(() -> context.getBean(Service.class).fail()).isInstanceOf(IllegalStateException.class);
		assertThat(events).containsExactly("lock:acquire", "tx:begin", "business:throw", "tx:rollback", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"REQUIRED", "REQUIRES_NEW", "NESTED", "THROW", "EARLY"})
	void innerLockFollowsAmbientTransaction(String path) throws Exception {
		OuterService outer = context.getBean(OuterService.class);
		var returned = new CountDownLatch(1);
		var complete = new CountDownLatch(1);
		try (var executor = Executors.newSingleThreadExecutor()) {
			var call = executor.submit(() -> {
				outer.invoke(path, returned, complete);
				return null;
			});
			try {
				assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
				assertThat(events).contains("lock:acquire");
				if (path.equals("REQUIRES_NEW")) {
					assertThat(events).containsSubsequence("tx:suspend", "tx:begin", "tx:commit", "tx:resume");
				} else if (path.equals("NESTED")) {
					assertThat(events).containsSubsequence("tx:savepoint", "tx:release-savepoint");
				}
				assertThat(locks.tryRun("k", () -> {})).isEqualTo(path.equals("EARLY"));
			} finally {
				complete.countDown();
			}
			if (path.equals("THROW")) {
				assertThatThrownBy(() -> call.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
					.hasRootCauseMessage("business");
				assertThat(events).endsWith("tx:rollback", "lock:release");
			} else {
				call.get(5, TimeUnit.SECONDS);
				if (!path.equals("EARLY")) {
					assertThat(events).endsWith("tx:commit", "lock:release");
				}
			}
			assertThat(locks.tryRun("k", () -> {})).isTrue();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void opaqueAsyncRejectionDefersReleaseUntilAmbientTransactionEnds(boolean rollback) {
		transactions.executeWithoutResult(status -> {
			assertThatThrownBy(() -> context.getBean(Service.class).opaqueAsync())
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("CompletionStage");
			assertThat(events).containsExactly("tx:begin", "lock:acquire");
			assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
			if (rollback) {
				status.setRollbackOnly();
			}
		});
		assertThat(events).containsExactly("tx:begin", "lock:acquire",
			rollback ? "tx:rollback" : "tx:commit", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void orderPrecedesRoutingAndTransactions() {
		assertThat(DistributedLockAspect.class.getAnnotation(Order.class).value())
			.isEqualTo(Ordered.HIGHEST_PRECEDENCE + 50).isEqualTo(DistributedLockAspect.ORDER);
	}

	@Test
	void onlyDirectOutermostReleaseWarns() {
		transactions.executeWithoutResult(status -> locks.run("k", WAIT, () -> {
			locks.run("k", WAIT, () -> events.add("business"));
			assertThat(warnings()).isEmpty();
		}));
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "business", "lock:release", "tx:commit");
		assertThat(warnings()).singleElement().asString().contains("event=lock_release_in_active_transaction",
			"key=lock:k", "@Transactional", "executeAfterCommit", "releaseAfterTransaction");
	}

	@Test
	void supplierReturnsBeforeCommitAndLockStaysHeld() {
		transactions.executeWithoutResult(status -> {
			String value = locks.executeAfterCommit("k", WAIT, () -> {
				events.add("business");
				return "v1";
			});
			assertThat(value).isEqualTo("v1");
			assertThat(events).containsExactly("tx:begin", "lock:acquire", "business");
		});
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "business", "tx:commit", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void fixedLeaseRunnableDefersUntilRollback() {
		transactions.executeWithoutResult(status -> {
			locks.runAfterCommit("k", WAIT, LEASE, () -> events.add("business"));
			assertThat(events).containsExactly("tx:begin", "lock:acquire", "business");
			status.setRollbackOnly();
		});
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "business", "tx:rollback", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void throwingActionStillReleasesAfterRollbackAndAllowsReacquisition() {
		IllegalStateException failure = new IllegalStateException("business");
		assertThatThrownBy(() -> transactions.executeWithoutResult(status ->
			locks.executeAfterCommit("k", WAIT, LEASE, () -> {
				events.add("business:throw");
				throw failure;
			}))).isSameAs(failure);
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "business:throw", "tx:rollback", "lock:release");
		assertThat(warnings()).isEmpty();
		events.clear();
		locks.runAfterCommit("k", WAIT, () -> events.add("retry"));
		assertThat(events).containsExactly("lock:acquire", "retry", "lock:release");
	}

	@Test
	void caughtActionFailureStillDefersReleaseUntilTheTransactionEnds() {
		IllegalStateException failure = new IllegalStateException("business");
		transactions.executeWithoutResult(status -> {
			assertThatThrownBy(() -> locks.executeAfterCommit("k", WAIT, () -> {
				throw failure;
			})).isSameAs(failure);
			assertThat(events).containsExactly("tx:begin", "lock:acquire");
			events.add("caught");
		});
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "caught", "tx:commit", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void manualAndReentrantHandlesCloseExactlyOnceAfterCompletion() {
		transactions.executeWithoutResult(status -> {
			LockHandle handle = locks.tryLock("k").orElseThrow();
			locks.runAfterCommit("k", WAIT, () -> events.add("business"));
			locks.releaseAfterTransaction(handle);
			assertThat(handle.isHeld()).isTrue();
		});
		assertThat(events).containsExactly("tx:begin", "lock:acquire", "business", "tx:commit", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void outsideTransactionReleasesImmediatelyEvenOnException() {
		assertThatThrownBy(() -> locks.executeAfterCommit("k", WAIT, () -> {
			throw new IllegalStateException("business");
		})).isInstanceOf(IllegalStateException.class);
		assertThat(events).containsExactly("lock:acquire", "lock:release");
		assertThat(warnings()).isEmpty();
	}

	@Test
	void activeTransactionWithoutSynchronizationReleasesImmediately() {
		TransactionSynchronizationManager.setActualTransactionActive(true);
		try {
			locks.runAfterCommit("k", WAIT, () -> events.add("business"));
			assertThat(events).containsExactly("lock:acquire", "business", "lock:release");
		} finally {
			TransactionSynchronizationManager.clear();
		}
	}

	@Test
	void registrationFailureFallsBackToImmediateRelease() {
		try (var sync = mockStatic(TransactionSynchronizationManager.class)) {
			sync.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(true);
			sync.when(TransactionSynchronizationManager::isSynchronizationActive).thenReturn(true);
			sync.when(() -> TransactionSynchronizationManager.registerSynchronization(any()))
				.thenThrow(new IllegalStateException("registration"));
			locks.runAfterCommit("k", WAIT, () -> events.add("business"));
			assertThat(events).containsExactly("lock:acquire", "business", "lock:release");
			assertThat(warnings()).anyMatch(message -> message.contains("lock_release_registration_failed"));
		}
	}

	private List<String> warnings() {
		return appender.list.stream().filter(event -> event.getLevel() == Level.WARN)
			.map(ILoggingEvent::getFormattedMessage).toList();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAspectJAutoProxy
	@EnableTransactionManagement
	static class Config {

		@Bean
		RecordingLockClient client() {
			return new RecordingLockClient();
		}

		@Bean
		LockTemplate template(RecordingLockClient client) {
			return new LockTemplate(client);
		}

		@Bean
		DistributedLockAspect aspect(LockTemplate template) {
			return new DistributedLockAspect(template);
		}

		@Bean
		RecordingTransactionManager transactionManager(RecordingLockClient client) {
			return new RecordingTransactionManager(client.events);
		}

		@Bean
		Service service(RecordingLockClient client) {
			return new Service(client.events);
		}

		@Bean
		OuterService outer(Service inner) {
			return new OuterService(inner);
		}
	}

	static class OuterService {
		private final Service inner;

		OuterService(Service inner) {
			this.inner = inner;
		}

		@Transactional
		public void invoke(String path, CountDownLatch returned, CountDownLatch complete) throws InterruptedException {
			try {
				switch (path) {
					case "REQUIRED" -> inner.commit();
					case "REQUIRES_NEW" -> inner.requiresNew();
					case "NESTED" -> inner.nested();
					case "THROW" -> inner.throwInOuter();
					case "EARLY" -> inner.early();
					default -> throw new AssertionError(path);
				}
			} finally {
				returned.countDown();
				assertThat(complete.await(10, TimeUnit.SECONDS)).isTrue();
			}
		}
	}

	static class Service {

		private final List<String> events;

		Service(List<String> events) {
			this.events = events;
		}

		@DistributedLock(name = "k")
		@Transactional
		public void commit() {
			events.add("business");
		}

		@DistributedLock(name = "k")
		@Transactional
		public void fail() {
			events.add("business:throw");
			throw new IllegalStateException("business");
		}

		@DistributedLock(name = "k")
		@Transactional(propagation = Propagation.REQUIRES_NEW)
		public void requiresNew() {
			events.add("business");
		}

		@DistributedLock(name = "k")
		@Transactional(propagation = Propagation.NESTED)
		public void nested() {
			events.add("business");
		}

		@DistributedLock(name = "k")
		public void throwInOuter() {
			throw new IllegalStateException("business");
		}

		@DistributedLock(name = "k", releaseAfterTransaction = false)
		public void early() {
			events.add("business");
		}

		@DistributedLock(name = "k")
		public Object opaqueAsync() {
			return new CompletableFuture<>();
		}
	}

	static class RecordingLockClient implements LockClient {

		private final LocalLockClient delegate = new LocalLockClient();
		final List<String> events = new ArrayList<>();

		@Override
		public boolean tryAcquire(String key, String token, Duration ttl) {
			events.add("lock:acquire");
			return delegate.tryAcquire(key, token, ttl);
		}

		@Override
		public boolean release(String key, String token) {
			events.add("lock:release");
			return delegate.release(key, token);
		}

		@Override
		public boolean renew(String key, String token, Duration ttl) {
			return delegate.renew(key, token, ttl);
		}
	}

	static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

		private final List<String> events;

		RecordingTransactionManager(List<String> events) {
			this.events = events;
			setNestedTransactionAllowed(true);
		}

		@Override
		protected Object doGetTransaction() {
			return new SavepointManager() {
				@Override
				public Object createSavepoint() {
					events.add("tx:savepoint");
					return new Object();
				}

				@Override
				public void rollbackToSavepoint(Object savepoint) {
					events.add("tx:rollback-savepoint");
				}

				@Override
				public void releaseSavepoint(Object savepoint) {
					events.add("tx:release-savepoint");
				}
			};
		}

		@Override
		protected boolean isExistingTransaction(Object transaction) {
			return TransactionSynchronizationManager.isActualTransactionActive();
		}

		@Override
		protected Object doSuspend(Object transaction) {
			events.add("tx:suspend");
			return transaction;
		}

		@Override
		protected void doResume(Object transaction, Object suspendedResources) {
			events.add("tx:resume");
		}

		@Override
		protected void doBegin(Object tx, TransactionDefinition definition) {
			events.add("tx:begin");
		}

		@Override
		protected void doCommit(DefaultTransactionStatus status) {
			events.add("tx:commit");
		}

		@Override
		protected void doRollback(DefaultTransactionStatus status) {
			events.add("tx:rollback");
		}
	}
}
