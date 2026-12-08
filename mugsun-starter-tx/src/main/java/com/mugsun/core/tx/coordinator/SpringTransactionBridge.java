package com.mugsun.core.tx.coordinator;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 隔离 Spring 事务接口引用的桥接器：仅当类路径存在 {@code PlatformTransactionManager} 时加载，
 * 让 {@link LocalTxCoordinator} 在真实关系库环境中开启并回滚真实的数据库事务。
 */
public final class SpringTransactionBridge {

	private final PlatformTransactionManager transactionManager;

	public SpringTransactionBridge(PlatformTransactionManager transactionManager) {
		this.transactionManager = transactionManager;
	}

	public static SpringTransactionBridge tryResolve(BeanFactory beanFactory) {
		ObjectProvider<PlatformTransactionManager> provider = beanFactory.getBeanProvider(PlatformTransactionManager.class);
		PlatformTransactionManager tm = provider.getIfAvailable();
		return tm == null ? null : new SpringTransactionBridge(tm);
	}

	public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
		if (spec.timeoutSeconds() > 0) {
			template.setTimeout(spec.timeoutSeconds());
		}
		if (spec.name() != null && !spec.name().isBlank()) {
			template.setName(spec.name());
		}
		Throwable[] failure = new Throwable[1];
		T result = template.execute(status -> {
			try {
				return action.execute();
			} catch (Throwable ex) {
				failure[0] = ex;
				if (spec.shouldRollback(ex)) {
					status.setRollbackOnly();
				}
				return null;
			}
		});
		if (failure[0] != null) {
			throw failure[0];
		}
		return result;
	}
}
