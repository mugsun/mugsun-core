package com.mugsun.core.lock.template;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只在类路径包含 spring-tx 时加载。 */
final class SpringTransactionLockBridge {

	private SpringTransactionLockBridge() {
	}

	static boolean isTransactionActive() {
		return TransactionSynchronizationManager.isActualTransactionActive();
	}

	static boolean defer(Runnable release) {
		if (!isTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
			return false;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCompletion(int status) {
				release.run();
			}
		});
		return true;
	}
}
