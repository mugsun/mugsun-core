package com.mugsun.core.tx.hook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ClassUtils;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 当前线程的 Spring 事务回调。可静态调用，也可注入后使用对应的实例方法。
 * 缺少 Spring 事务支持、事务同步未开启或再次向正在完成的同一事务注册时，按无事务处理。
 * 回调中的 {@code REQUIRES_NEW} 使用独立的事务同步。
 * {@code NESTED} 与外层共享物理事务，所有回调均等待外层完成。回滚到保存点时，
 * 在该保存点之后注册的提交回调被丢弃，完成回调最终收到 {@link CompletionStatus#ROLLED_BACK}。
 * 监听器抛出的运行时异常会记录日志，不会中断调用方或后续监听器。
 */
public final class TransactionHooks {

	private static final Logger log = LoggerFactory.getLogger(TransactionHooks.class);
	private static final String SPRING_TX_MANAGER = "org.springframework.transaction.support.TransactionSynchronizationManager";

	/** 创建无状态的事务回调组件。 */
	public TransactionHooks() {
	}

	/**
	 * 判断本次注册是否会延后到事务完成时执行。
	 *
	 * @return 当前有实际事务且能接收新的同步回调时为真
	 */
	public static boolean isTransactionActive() {
		// 运行上下文可以屏蔽依赖，实际加载桥接类的加载器也必须能解析它。
		ClassLoader context = ClassUtils.getDefaultClassLoader();
		ClassLoader owner = TransactionHooks.class.getClassLoader();
		return ClassUtils.isPresent(SPRING_TX_MANAGER, context)
			&& (context == owner || ClassUtils.isPresent(SPRING_TX_MANAGER, owner))
			&& SpringTransactionHookBridge.isActive();
	}

	/**
	 * 在事务成功提交后执行。无可用事务时立即执行。
	 *
	 * @param action 非空监听器
	 */
	public static void afterCommit(Runnable action) {
		Objects.requireNonNull(action, "action");
		if (isTransactionActive()) {
			SpringTransactionHookBridge.afterCommit(() -> invoke(action));
		} else {
			invoke(action);
		}
	}

	/**
	 * 在事务完成后执行，无论提交还是回滚。无可用事务时立即执行。
	 *
	 * @param action 非空监听器
	 */
	public static void afterCompletion(Runnable action) {
		Objects.requireNonNull(action, "action");
		afterCompletion(status -> action.run());
	}

	/**
	 * 在事务完成后接收完成状态。无可用事务时立即传入 {@link CompletionStatus#NO_TRANSACTION}。
	 *
	 * @param action 非空状态监听器
	 */
	public static void afterCompletion(Consumer<CompletionStatus> action) {
		Objects.requireNonNull(action, "action");
		if (isTransactionActive()) {
			SpringTransactionHookBridge.afterCompletion(status -> invoke(() -> action.accept(status)));
		} else {
			invoke(() -> action.accept(CompletionStatus.NO_TRANSACTION));
		}
	}

	/**
	 * 在事务回滚或完成状态未知时执行。无可用事务时忽略。
	 *
	 * @param action 非空监听器
	 */
	public static void afterRollback(Runnable action) {
		Objects.requireNonNull(action, "action");
		afterCompletion(status -> {
			if (status == CompletionStatus.ROLLED_BACK || status == CompletionStatus.UNKNOWN) {
				action.run();
			}
		});
	}

	private static void invoke(Runnable action) {
		try {
			action.run();
		} catch (RuntimeException ex) {
			log.warn("事务回调执行失败，继续执行后续回调", ex);
		}
	}

	/**
	 * 注入组件后调用 {@link #afterCommit(Runnable)}。
	 *
	 * @param action 非空监听器
	 */
	public void onAfterCommit(Runnable action) {
		afterCommit(action);
	}

	/**
	 * 注入组件后调用 {@link #afterCompletion(Runnable)}。
	 *
	 * @param action 非空监听器
	 */
	public void onAfterCompletion(Runnable action) {
		afterCompletion(action);
	}

	/**
	 * 注入组件后调用 {@link #afterCompletion(Consumer)}。
	 *
	 * @param action 非空状态监听器
	 */
	public void onAfterCompletion(Consumer<CompletionStatus> action) {
		afterCompletion(action);
	}

	/**
	 * 注入组件后调用 {@link #afterRollback(Runnable)}。
	 *
	 * @param action 非空监听器
	 */
	public void onAfterRollback(Runnable action) {
		afterRollback(action);
	}
}
