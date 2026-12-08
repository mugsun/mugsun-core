package com.mugsun.core.tx.coordinator;

import com.mugsun.core.tx.context.TxContext;

import java.util.UUID;

/**
 * 本地事务协调器：当容器存在 Spring {@code PlatformTransactionManager} 时开启真实的数据库事务并在匹配回滚规则时回滚；
 * 无事务管理器时退化为轻量本地 XID 上下文边界，保持测试与无库服务透明可用。
 */
public class LocalTxCoordinator implements TxCoordinator {

	private final SpringTransactionBridge springBridge;

	public LocalTxCoordinator() {
		this(null);
	}

	public LocalTxCoordinator(SpringTransactionBridge springBridge) {
		this.springBridge = springBridge;
	}

	@Override
	public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
		String existing = TxContext.currentXid();
		if (existing != null) {
			return runAction(spec, action);
		}
		String xid = "local-" + UUID.randomUUID().toString().replace("-", "");
		String previous = TxContext.bind(xid);
		try {
			return runAction(spec, action);
		} finally {
			TxContext.restore(previous);
		}
	}

	private <T> T runAction(TxSpec spec, TxAction<T> action) throws Throwable {
		if (springBridge != null) {
			return springBridge.execute(spec, action);
		}
		return action.execute();
	}

	@Override
	public String currentXid() {
		return TxContext.currentXid();
	}
}
