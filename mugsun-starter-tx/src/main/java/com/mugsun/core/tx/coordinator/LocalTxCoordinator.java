package com.mugsun.core.tx.coordinator;

import com.mugsun.core.tx.context.TxContext;

import java.util.UUID;

/**
 * 本地事务协调器：为单体、无 Seata 的开发和测试环境提供透明语义，绑定本地关联 XID 并在退出时恢复。
 */
public class LocalTxCoordinator implements TxCoordinator {

	@Override
	public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
		String existing = TxContext.currentXid();
		if (existing != null) {
			return action.execute();
		}
		String xid = "local-" + UUID.randomUUID().toString().replace("-", "");
		String previous = TxContext.bind(xid);
		try {
			return action.execute();
		} finally {
			TxContext.restore(previous);
		}
	}

	@Override
	public String currentXid() {
		return TxContext.currentXid();
	}
}
