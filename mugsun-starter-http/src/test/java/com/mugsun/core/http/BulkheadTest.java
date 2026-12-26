package com.mugsun.core.http;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 舱壁信号量：满了立即拒 / 等待后放行 / 释放归还（maxWaitDuration=0 与等待两种口径） */
class BulkheadTest {

	@Test
	void rejectsImmediatelyWhenFullAndZeroWait() throws Exception {
		Bulkhead bulkhead = new Bulkhead("demo", 1, Duration.ZERO);
		assertThat(bulkhead.tryAcquire()).isTrue();
		assertThat(bulkhead.availablePermits()).isZero();
		assertThat(bulkhead.tryAcquire()).isFalse();
		bulkhead.release();
		assertThat(bulkhead.availablePermits()).isEqualTo(1);
		assertThat(bulkhead.tryAcquire()).isTrue();
		bulkhead.release();
	}

	@Test
	void waitsForPermitWhenConfigured() throws Exception {
		Bulkhead bulkhead = new Bulkhead("demo", 1, Duration.ofSeconds(5));
		assertThat(bulkhead.tryAcquire()).isTrue();
		Thread releaser = new Thread(() -> {
			try {
				Thread.sleep(100);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			bulkhead.release();
		});
		releaser.start();
		assertThat(bulkhead.tryAcquire()).isTrue();
		releaser.join(10_000);
		bulkhead.release();
	}

	@Test
	void doubleReleaseDoesNotExceedCapacity() {
		Bulkhead bulkhead = new Bulkhead("demo", 2, Duration.ZERO);
		assertThat(bulkhead.tryAcquire()).isTrue();
		bulkhead.release();
		bulkhead.release();
		assertThat(bulkhead.availablePermits()).isEqualTo(2);
	}

	@Test
	void invalidCapacityIsRejected() {
		assertThatThrownBy(() -> new Bulkhead("demo", 0, Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
	}
}
