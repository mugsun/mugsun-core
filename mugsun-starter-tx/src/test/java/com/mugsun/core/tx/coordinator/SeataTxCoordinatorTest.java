package com.mugsun.core.tx.coordinator;

import com.mugsun.core.tx.context.TxContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class SeataTxCoordinatorTest {

	private static final TxSpec DEFAULT = new TxSpec("test", 10, List.of());
	private static final TxSpec NARROW = new TxSpec("test", 10, List.of(IllegalArgumentException.class));
	private final FakeTransaction tx = FakeContext.getCurrentOrCreate();

	@AfterEach
	void clear() {
		FakeContext.current.remove();
		TxContext.restore(null);
	}

	@Test
	void checkedCommitFailureNeverTriggersRollbackOrAnotherCommit() throws Exception {
		SeataTxCoordinator coordinator = new SeataTxCoordinator(FakeContext.class);
		TxContext.bind("outer");
		for (TxSpec spec : List.of(DEFAULT, NARROW)) {
			tx.commits = 0;
			tx.failure = new Exception("commit failed");
			Throwable caught = catchThrowable(() -> coordinator.execute(spec, () -> {
				assertThat(TxContext.currentXid()).isEqualTo("test-xid");
				return "ok";
			}));
			assertThat(caught).isSameAs(tx.failure);
			assertThat(caught.getSuppressed()).singleElement().satisfies(error ->
				assertThat(error).hasMessageContaining("commit").hasMessageContaining("test-xid"));
			assertThat(tx.commits).isOne();
			assertThat(tx.rollbacks).isZero();
			assertThat(TxContext.currentXid()).isEqualTo("outer");
		}
	}

	@Test
	void rollbackFailureDoesNotHideBusinessException() throws Exception {
		SeataTxCoordinator coordinator = new SeataTxCoordinator(FakeContext.class);
		Exception business = new Exception("business failed");
		tx.failure = new Exception("rollback failed");
		Throwable caught = catchThrowable(() -> coordinator.execute(DEFAULT, () -> { throw business; }));
		assertThat(caught).isSameAs(business).hasSuppressedException(tx.failure);
		assertThat(tx.failure.getSuppressed()[0]).hasMessageContaining("rollback").hasMessageContaining("test-xid");
		assertThat(tx.rollbacks).isOne();
		assertThat(tx.commits).isZero();
		assertThat(TxContext.currentXid()).isNull();
	}

	@Test
	void excludedBusinessFailureStillCommitsOnce() throws Exception {
		SeataTxCoordinator coordinator = new SeataTxCoordinator(FakeContext.class);
		Exception business = new Exception("excluded");
		assertThat(catchThrowable(() -> coordinator.execute(NARROW, () -> { throw business; }))).isSameAs(business);
		assertThat(tx.commits).isOne();
		assertThat(tx.rollbacks).isZero();
	}

	static class FakeContext {
		static final ThreadLocal<FakeTransaction> current = ThreadLocal.withInitial(FakeTransaction::new);

		public static FakeTransaction getCurrentOrCreate() { return current.get(); }
		public static FakeTransaction getCurrent() { return current.get(); }
	}

	static class FakeTransaction {
		int commits;
		int rollbacks;
		Exception failure;

		public void begin(int timeout, String name) { }
		public String getXid() { return "test-xid"; }

		public void commit() throws Exception {
			commits++;
			if (failure != null) {
				throw failure;
			}
		}

		public void rollback() throws Exception {
			rollbacks++;
			if (failure != null) {
				throw failure;
			}
		}
	}
}
