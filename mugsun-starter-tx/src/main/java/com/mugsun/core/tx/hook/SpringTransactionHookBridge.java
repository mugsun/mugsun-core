package com.mugsun.core.tx.hook;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;

/** 隔离可选的 spring-tx 依赖。 */
final class SpringTransactionHookBridge {

	// Spring 在 afterCommit 中仍可能报告同步已开启，但已取出本轮要执行的回调快照。
	private static final ThreadLocal<Deque<TransactionSynchronization>> COMPLETING = new ThreadLocal<>();

	private SpringTransactionHookBridge() {
	}

	static boolean isActive() {
		if (!TransactionSynchronizationManager.isActualTransactionActive()
			|| !TransactionSynchronizationManager.isSynchronizationActive()) {
			return false;
		}
		Deque<TransactionSynchronization> stack = COMPLETING.get();
		if (stack != null) {
			for (TransactionSynchronization active : TransactionSynchronizationManager.getSynchronizations()) {
				for (TransactionSynchronization completing : stack) {
					if (active == completing) {
						return false;
					}
				}
			}
		}
		return true;
	}

	static void afterCommit(Runnable action) {
		TransactionSynchronizationManager.registerSynchronization(new Hook() {
			@Override
			public void afterCommit() {
				if (!rolledBack) {
					inCallback(this, action);
				}
			}
		});
	}

	static void afterCompletion(Consumer<CompletionStatus> action) {
		TransactionSynchronizationManager.registerSynchronization(new Hook() {
			@Override
			public void afterCompletion(int status) {
				CompletionStatus result = rolledBack ? CompletionStatus.ROLLED_BACK : switch (status) {
					case STATUS_COMMITTED -> CompletionStatus.COMMITTED;
					case STATUS_ROLLED_BACK -> CompletionStatus.ROLLED_BACK;
					default -> CompletionStatus.UNKNOWN;
				};
				inCallback(this, () -> action.accept(result));
			}
		});
	}

	private abstract static class Hook implements TransactionSynchronization {
		private final Set<Object> laterSavepoints = Collections.newSetFromMap(new IdentityHashMap<>());
		boolean rolledBack;

		@Override
		public void savepoint(Object savepoint) {
			laterSavepoints.add(savepoint);
		}

		@Override
		public void savepointRollback(Object savepoint) {
			// 未观察到创建说明本钩子在该保存点之后注册，所属的变更已被撤销。
			if (!laterSavepoints.contains(savepoint)) {
				rolledBack = true;
			}
		}
	}

	private static void inCallback(TransactionSynchronization identity, Runnable action) {
		Deque<TransactionSynchronization> stack = COMPLETING.get();
		if (stack == null) {
			stack = new ArrayDeque<>();
			COMPLETING.set(stack);
		}
		stack.push(identity);
		try {
			action.run();
		} finally {
			stack.pop();
			if (stack.isEmpty()) {
				COMPLETING.remove();
			}
		}
	}
}
