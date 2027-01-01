package com.mugsun.core.tx.hook;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mugsun.core.tx.config.MugsunTxAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.OverridingClassLoader;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ClassUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionHooksTest {

	private final List<String> events = new ArrayList<>();
	private final TransactionTemplate transactions = new TransactionTemplate(new RecordingManager(events));

	@Test
	void requiresNewInsideAfterCommitHasItsOwnCompletionAndRestoresOuterIdentity() {
		var manager = new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:hooks_new"));
		var inner = new TransactionTemplate(manager);
		inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		new TransactionTemplate(manager).executeWithoutResult(outer -> TransactionHooks.afterCommit(() -> {
			inner.executeWithoutResult(tx -> {
				TransactionHooks.afterCommit(() -> events.add("inner commit"));
				TransactionHooks.afterCompletion(status -> events.add(status.name()));
				events.add("inner work");
			});
			TransactionHooks.afterCompletion(status -> events.add("outer " + status));
			inner.executeWithoutResult(tx -> {
				TransactionHooks.afterCommit(() -> events.add("unexpected"));
				TransactionHooks.afterCompletion(status -> events.add(status.name()));
				tx.setRollbackOnly();
				events.add("rollback work");
			});
		}));
		assertThat(events).containsExactly("inner work", "inner commit", "COMMITTED", "outer NO_TRANSACTION",
			"rollback work", "ROLLED_BACK");
	}

	@Test
	void nestedSavepointsDeferUntilOuterCompletionAndDiscardOnlyRolledBackWork() {
		var manager = new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:hooks_nested"));
		var nested = new TransactionTemplate(manager);
		nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
		new TransactionTemplate(manager).executeWithoutResult(outer -> {
			TransactionHooks.afterCommit(() -> events.add("outer"));
			nested.executeWithoutResult(tx -> TransactionHooks.afterCommit(() -> events.add("retained")));
			nested.executeWithoutResult(tx -> {
				TransactionHooks.afterCommit(() -> events.add("unexpected"));
				TransactionHooks.afterCompletion(status -> events.add(status.name()));
				tx.setRollbackOnly();
			});
			assertThat(events).isEmpty();
		});
		assertThat(events).containsExactly("outer", "retained", "ROLLED_BACK");
	}
	private final TransactionHooks hooks = new TransactionHooks();

	@Test
	void noTransactionRunsImmediatelyExceptRollback() {
		assertImmediateHooks();
	}

	private void assertImmediateHooks() {
		assertThat(TransactionHooks.isTransactionActive()).isFalse();
		registerAll();
		assertThat(events).containsExactly("commit", "completion", "NO_TRANSACTION");
	}

	@Test
	void bothSynchronizationAndActualTransactionAreRequired() {
		try {
			TransactionSynchronizationManager.setActualTransactionActive(true);
			assertImmediateHooks();
			events.clear();
			TransactionSynchronizationManager.setActualTransactionActive(false);
			TransactionSynchronizationManager.initSynchronization();
			assertImmediateHooks();
			assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
		} finally {
			TransactionSynchronizationManager.clear();
		}
	}

	@Test
	void commitHooksRunOnlyAfterTheManagerCommits() {
		transactions.executeWithoutResult(status -> {
			assertThat(TransactionHooks.isTransactionActive()).isTrue();
			registerAll();
			assertThat(events).containsExactly("begin");
		});
		assertThat(events).containsExactly("begin", "doCommit", "commit", "completion", "COMMITTED");
		assertThat(TransactionHooks.isTransactionActive()).isFalse();
	}

	@Test
	void rollbackSkipsCommitAndNotifiesAfterRollback() {
		transactions.executeWithoutResult(status -> {
			registerAll();
			status.setRollbackOnly();
			assertThat(events).containsExactly("begin");
		});
		assertThat(events).containsExactly("begin", "doRollback", "completion", "ROLLED_BACK", "rollback");
	}

	@Test
	void unknownCompletionRunsRollbackAndReportsUnknown() {
		TransactionSynchronizationManager.initSynchronization();
		TransactionSynchronizationManager.setActualTransactionActive(true);
		try {
			registerAll();
			for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) {
				synchronization.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);
			}
			assertThat(events).containsExactly("completion", "UNKNOWN", "rollback");
		} finally {
			TransactionSynchronizationManager.clear();
		}
	}

	@Test
	void listenerFailuresAreLoggedAndDoNotPreventFollowingListeners() {
		Logger logger = (Logger) LoggerFactory.getLogger(TransactionHooks.class);
		ListAppender<ILoggingEvent> logs = new ListAppender<>();
		logs.start();
		logger.addAppender(logs);
		try {
			registerThrowingListeners();
			assertThat(events).containsExactly("second", "NO_TRANSACTION");
			events.clear();
			transactions.executeWithoutResult(status -> registerThrowingListeners());
			assertThat(events).containsExactly("begin", "doCommit", "second", "COMMITTED");
			events.clear();
			transactions.executeWithoutResult(status -> {
				TransactionHooks.afterRollback(this::fail);
				TransactionHooks.afterRollback(() -> events.add("second"));
				status.setRollbackOnly();
			});
			assertThat(events).containsExactly("begin", "doRollback", "second");
			assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.WARN)
				.hasSize(5).allSatisfy(event -> assertThat(event.getThrowableProxy().getMessage()).isEqualTo("listener"));
		} finally {
			logger.detachAppender(logs);
			logs.stop();
		}
	}

	@Test
	void nestedHooksRunImmediatelyAndCallbackStateDoesNotLeak() {
		transactions.executeWithoutResult(status -> {
			TransactionHooks.afterCommit(() -> {
				assertThat(TransactionHooks.isTransactionActive()).isFalse();
				events.add("outer");
				registerAll();
				events.add("end");
			});
			TransactionHooks.afterCompletion(() -> TransactionHooks.afterCommit(() -> events.add("nested")));
		});
		transactions.executeWithoutResult(status -> {
			assertThat(TransactionHooks.isTransactionActive()).isTrue();
			TransactionHooks.afterCommit(() -> events.add("next"));
		});
		assertThat(events).containsExactly("begin", "doCommit", "outer", "commit", "completion",
			"NO_TRANSACTION", "end", "nested", "begin", "doCommit", "next");
	}

	@Test
	void nestedRollbackListenerFailureDoesNotSuppressLaterCallbacks() {
		transactions.executeWithoutResult(status -> {
			TransactionHooks.afterRollback(() -> {
				events.add("outer");
				TransactionHooks.afterCommit(this::fail);
				registerAll();
				events.add("end");
			});
			TransactionHooks.afterCompletion(result -> events.add(result.name()));
			status.setRollbackOnly();
		});
		assertThat(events).containsExactly("begin", "doRollback", "outer", "commit", "completion",
			"NO_TRANSACTION", "end", "ROLLED_BACK");
	}

	@Test
	void nullListenersFailAtRegistration() {
		assertThatNullPointerException().isThrownBy(() -> TransactionHooks.afterCommit(null));
		assertThatNullPointerException().isThrownBy(() -> TransactionHooks.afterCompletion((Runnable) null));
		assertThatNullPointerException().isThrownBy(() -> TransactionHooks.afterCompletion((Consumer<CompletionStatus>) null));
		assertThatNullPointerException().isThrownBy(() -> TransactionHooks.afterRollback(null));
		transactions.executeWithoutResult(status -> {
			assertThatNullPointerException().isThrownBy(() -> hooks.onAfterCommit(null));
			assertThatNullPointerException().isThrownBy(() -> hooks.onAfterRollback(null));
			assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
		});
	}

	@Test
	void autoConfigurationWorksWithSpringTxFilteredOut() {
		var runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunTxAutoConfiguration.class))
			.withPropertyValues("mugsun.tx.enabled=true", "mugsun.tx.mode=local")
			.withClassLoader(new FilteredClassLoader("org.springframework.transaction"));
		transactions.executeWithoutResult(tx -> {
			assertThat(TransactionHooks.isTransactionActive()).isTrue();
			runner.run(context -> {
				assertThat(context).hasNotFailed().hasSingleBean(TransactionHooks.class);
				assertThat(ClassUtils.isPresent(TransactionSynchronizationManager.class.getName(),
					ClassUtils.getDefaultClassLoader())).isFalse();
				assertThat(TransactionHooks.isTransactionActive()).isFalse();
				TransactionHooks bean = context.getBean(TransactionHooks.class);
				bean.onAfterCommit(() -> events.add("immediate"));
				bean.onAfterCompletion(status -> events.add(status.name()));
				bean.onAfterRollback(() -> events.add("unexpected"));
				assertThat(events).containsExactly("begin", "immediate", "NO_TRANSACTION");
				assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
			});
			assertThat(TransactionHooks.isTransactionActive()).isTrue();
		});
		assertThat(events).containsExactly("begin", "immediate", "NO_TRANSACTION", "doCommit");
	}

	@Test
	void hooksLoadedWithoutSpringTxNeverLinkTheBridge() throws Exception {
		// 重新加载入口类，避免复用测试类路径中已初始化的静态检测结果。
		try (var filtered = new FilteredClassLoader("org.springframework.transaction")) {
			ClassLoader isolated = new OverridingClassLoader(filtered) {
				@Override
				protected boolean isEligibleForOverriding(String name) {
					return name.equals(TransactionHooks.class.getName());
				}
			};
			assertThatThrownBy(() -> isolated.loadClass(TransactionSynchronizationManager.class.getName()))
				.isInstanceOf(ClassNotFoundException.class);
			Class<?> type = isolated.loadClass(TransactionHooks.class.getName());
			assertThat(type.getClassLoader()).isSameAs(isolated);
			assertThat(type.getMethod("isTransactionActive").invoke(null)).isEqualTo(false);
			type.getMethod("afterCommit", Runnable.class).invoke(null, (Runnable) () -> events.add("commit"));
			Consumer<CompletionStatus> listener = status -> events.add(status.name());
			type.getMethod("afterCompletion", Consumer.class).invoke(null, listener);
			type.getMethod("afterRollback", Runnable.class).invoke(null, (Runnable) () -> events.add("rollback"));
			assertThat(events).containsExactly("commit", "NO_TRANSACTION");
		}
	}

	private void registerAll() {
		hooks.onAfterCommit(() -> events.add("commit"));
		hooks.onAfterCompletion(() -> events.add("completion"));
		hooks.onAfterCompletion(status -> events.add(status.name()));
		hooks.onAfterRollback(() -> events.add("rollback"));
	}

	private void registerThrowingListeners() {
		TransactionHooks.afterCommit(this::fail);
		TransactionHooks.afterCommit(() -> events.add("second"));
		TransactionHooks.afterCompletion(status -> fail());
		TransactionHooks.afterCompletion(status -> events.add(status.name()));
	}

	private void fail() {
		throw new IllegalStateException("listener");
	}

	private static class RecordingManager extends AbstractPlatformTransactionManager {

		private final List<String> events;

		RecordingManager(List<String> events) {
			this.events = events;
		}

		@Override
		protected Object doGetTransaction() {
			return new Object();
		}

		@Override
		protected void doBegin(Object tx, TransactionDefinition definition) {
			events.add("begin");
		}

		@Override
		protected void doCommit(DefaultTransactionStatus status) {
			events.add("doCommit");
		}

		@Override
		protected void doRollback(DefaultTransactionStatus status) {
			events.add("doRollback");
		}
	}
}
