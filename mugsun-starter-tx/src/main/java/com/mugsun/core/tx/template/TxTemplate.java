package com.mugsun.core.tx.template;

import com.mugsun.core.tx.coordinator.TxAction;
import com.mugsun.core.tx.coordinator.TxCoordinator;
import com.mugsun.core.tx.coordinator.TxSpec;

import java.util.List;
import java.util.Objects;

/**
 * 编程式分布式事务模板：适合细粒度控制事务边界的场景。
 */
public class TxTemplate {

	private final TxCoordinator coordinator;
	private final int defaultTimeoutSeconds;

	public TxTemplate(TxCoordinator coordinator, int defaultTimeoutSeconds) {
		this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
		this.defaultTimeoutSeconds = defaultTimeoutSeconds <= 0 ? 60 : defaultTimeoutSeconds;
	}

	public <T> T execute(String name, TxAction<T> action) throws Throwable {
		return execute(new TxSpec(name, defaultTimeoutSeconds, List.of(Exception.class)), action);
	}

	public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
		return coordinator.execute(spec, action);
	}

	public String currentXid() {
		return coordinator.currentXid();
	}
}
