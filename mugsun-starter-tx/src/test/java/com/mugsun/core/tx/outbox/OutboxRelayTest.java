package com.mugsun.core.tx.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class OutboxRelayTest {

	@Test
	void wakeupsCoalesceWhileQueuedAndShutdownRejectionDoesNotEscape() {
		var scheduler = mock(ScheduledExecutorService.class);
		var restarted = mock(ScheduledExecutorService.class);
		var executors = new ArrayList<>(List.of(scheduler, restarted));
		List<Runnable> queue = new ArrayList<>();
		doAnswer(call -> queue.add(call.getArgument(0))).when(scheduler).execute(any(Runnable.class));
		doAnswer(call -> queue.add(call.getArgument(0))).when(restarted).execute(any(Runnable.class));
		var relay = new OutboxRelay(new InMemoryStore(), event -> {}, 1, 0, 50, 1000, 1000) {
			@Override
			ScheduledExecutorService createScheduler() {
				return executors.removeFirst();
			}

			@Override
			public int pollOnce() {
				triggerAsync();
				triggerAsync();
				return 0;
			}
		};
		relay.start();
		for (int i = 0; i < 100; i++) {
			relay.triggerAsync();
		}
		assertThat(queue).hasSize(1);
		queue.removeFirst().run();
		assertThat(queue).hasSize(1);
		doThrow(new RejectedExecutionException()).when(scheduler).execute(any(Runnable.class));
		queue.removeFirst().run();
		assertThat(queue).isEmpty();
		doAnswer(call -> queue.add(call.getArgument(0))).when(scheduler).execute(any(Runnable.class));
		relay.triggerAsync();
		assertThat(queue).hasSize(1);
		Runnable stale = queue.removeFirst();
		relay.stop();
		relay.start();
		relay.triggerAsync();
		stale.run();
		relay.triggerAsync();
		assertThat(queue).hasSize(1);
		relay.close();
	}

	@Test
	void twoRelaysMustNotPublishExpiredBatchTail() throws Exception {
		Instant start = Instant.parse("2026-01-01T00:00:00Z");
		MutableClock clock = new MutableClock(start);
		InMemoryStore store = new InMemoryStore();
		store.add(event("head", start));
		store.add(event("tail", start));
		CountDownLatch headStarted = new CountDownLatch(1);
		CountDownLatch releaseHead = new CountDownLatch(1);
		List<String> published = new ArrayList<>();
		OutboxPublisher publisher = event -> {
			synchronized (published) {
				published.add(event.id());
			}
			if (event.id().equals("head")) {
				headStarted.countDown();
				try {
					releaseHead.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		};
		OutboxRelay relayA = new OutboxRelay(store, publisher, "a", 2, 3, 50, 50, 1000, clock);
		OutboxRelay relayB = new OutboxRelay(store, publisher, "b", 2, 3, 50, 50, 1000, clock);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			var first = executor.submit(relayA::pollOnce);
			assertThat(headStarted.await(10, TimeUnit.SECONDS)).isTrue();
			clock.advanceMillis(1001);
			store.reclaim("tail");
			assertThat(relayB.pollOnce()).isEqualTo(1);
			releaseHead.countDown();
			assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(1);
		} finally {
			releaseHead.countDown();
			executor.shutdownNow();
			relayA.close();
			relayB.close();
		}

		assertThat(published).containsExactly("head", "tail");
	}

	@Test
	void leaseCutoffMovesPerEventAndSlowCheckCannotPublishAtExpiry() {
		Instant start = Instant.parse("2026-01-01T00:00:00Z");
		MutableClock clock = new MutableClock(start);
		InMemoryStore store = new InMemoryStore();
		store.add(event("head", start));
		store.add(event("tail", start));
		List<Instant> cutoffs = new ArrayList<>();
		store.onClaimCheck = cutoff -> {
			cutoffs.add(cutoff);
			if (cutoffs.size() == 2) {
				clock.advanceMillis(1000);
			}
		};
		List<String> published = new ArrayList<>();
		OutboxRelay relay = new OutboxRelay(store, event -> {
			published.add(event.id());
			clock.advanceMillis(400);
		}, "relay", 2, 3, 50, 50, 1000, clock);
		try {
			assertThat(relay.pollOnce()).isEqualTo(1);
			assertThat(published).containsExactly("head");
			assertThat(cutoffs).containsExactly(start.minusMillis(1000), start.minusMillis(600));
		} finally {
			relay.close();
		}
	}

	@Test
	void freshRowKeepsItsFullLeaseAcrossLoopDeadlineButNoFurtherRowIsClaimed() {
		Instant start = Instant.EPOCH;
		MutableClock clock = new MutableClock(start);
		InMemoryStore store = new InMemoryStore();
		store.add(event("a", start));
		store.add(event("b", start));
		store.add(event("c", start));
		List<String> published = new ArrayList<>();
		store.onClaimCheck = cutoff -> {
			if (!published.isEmpty()) {
				clock.advanceMillis(2);
			}
		};
		try (var relay = new OutboxRelay(store, e -> {
			published.add(e.id());
			if ("a".equals(e.id())) {
				clock.advanceMillis(999);
			}
		}, "w", 3, 0, 50, 50, 1000, clock)) {
			assertThat(relay.pollOnce()).isEqualTo(2);
			assertThat(published).containsExactly("a", "b");
			assertThat(store.isClaimedBy("c", "w")).isFalse();
			assertThat(relay.pollOnce()).isOne();
			assertThat(published).containsExactly("a", "b", "c");
		}
	}

	@Test
	void zeroRowMarkSentDoesNotIncrementSentCount() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		MutableClock clock = new MutableClock(now);
		InMemoryStore store = new InMemoryStore();
		store.failSent = true;
		store.add(event("one", now));
		OutboxRelay relay = new OutboxRelay(store, event -> { }, "relay", 1, 3, 50, 50, 1000, clock);
		try {
			assertThat(relay.pollOnce()).isZero();
		} finally {
			relay.close();
		}
	}

	@Test
	void jdbcRejectsExpiredClaimsAndUpdatesFromOtherWorkers() {
		JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
			"jdbc:h2:mem:relay_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1", "sa", ""));
		JdbcOutboxStore store = new JdbcOutboxStore(jdbc);
		jdbc.execute(store.createTableDdl());
		store.insert(event("jdbc", Instant.now()));
		Instant claimedAt = store.databaseNow();

		assertThat(store.claimBatch("worker", 1, claimedAt)).hasSize(1);
		assertThat(store.isClaimedBy("jdbc", "worker", claimedAt.minusMillis(1))).isTrue();
		assertThat(store.isClaimedBy("jdbc", "worker", claimedAt)).isFalse();
		assertThat(store.isClaimedBy("jdbc", "other", claimedAt.minusMillis(1))).isFalse();
		assertThat(store.tryMarkSent("jdbc", "other", claimedAt)).isFalse();
		assertThat(store.tryMarkRetry("jdbc", "other", 1, claimedAt, "err")).isFalse();
		assertThat(store.tryMarkDead("jdbc", "other", 1, "err")).isFalse();
		assertThat(store.isClaimedBy("jdbc", "worker")).isTrue();
		assertThat(store.tryMarkSent("jdbc", "worker", claimedAt)).isTrue();
		assertThat(store.tryMarkSent("jdbc", "worker", claimedAt)).isFalse();
	}

	private static OutboxEvent event(String id, Instant now) {
		return new OutboxEvent(id, "topic", "", "", "", "", "{}", Map.of(),
			OutboxStatus.PENDING, 0, now, now, "");
	}

	static final class MutableClock extends Clock {
		private final AtomicReference<Instant> current;

		MutableClock(Instant initial) {
			this.current = new AtomicReference<>(initial);
		}

		void advanceMillis(long millis) {
			current.updateAndGet(value -> value.plusMillis(millis));
		}

		@Override
		public ZoneId getZone() {
			return ZoneId.of("UTC");
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return current.get();
		}
	}

	static final class InMemoryStore implements OutboxStore {
		private final Map<String, Entry> entries = new LinkedHashMap<>();
		boolean failSent;
		Consumer<Instant> onClaimCheck = cutoff -> { };

		synchronized void add(OutboxEvent event) {
			entries.put(event.id(), new Entry(event));
		}

		synchronized void reclaim(String id) {
			Entry entry = entries.get(id);
			entry.status = OutboxStatus.PENDING;
			entry.worker = null;
			entry.lockedAt = null;
		}

		@Override
		public void insert(OutboxEvent event) {
			add(event);
		}

		@Override
		public synchronized List<OutboxEvent> claimBatch(String workerId, int limit, Instant now) {
			List<OutboxEvent> claimed = new ArrayList<>();
			for (Entry entry : entries.values()) {
				if (claimed.size() >= limit) {
					break;
				}
				if (entry.status == OutboxStatus.PENDING && !entry.event.nextRetryAt().isAfter(now)) {
					entry.status = OutboxStatus.PROCESSING;
					entry.worker = workerId;
					entry.lockedAt = now;
					claimed.add(entry.processingEvent());
				}
			}
			return claimed;
		}

		@Override
		public synchronized boolean isClaimedBy(String eventId, String workerId) {
			Entry entry = entries.get(eventId);
			return entry != null && entry.status == OutboxStatus.PROCESSING && workerId.equals(entry.worker);
		}

		@Override
		public synchronized boolean isClaimedBy(String eventId, String workerId, Instant leaseCutoff) {
			onClaimCheck.accept(leaseCutoff);
			Entry entry = entries.get(eventId);
			return entry != null && entry.status == OutboxStatus.PROCESSING && workerId.equals(entry.worker)
				&& entry.lockedAt != null && entry.lockedAt.isAfter(leaseCutoff);
		}

		@Override
		public int resetStaleProcessing(Instant staleBefore, Instant now) {
			return 0;
		}

		@Override
		public void markSent(String eventId, String workerId, Instant sentAt) {
			tryMarkSent(eventId, workerId, sentAt);
		}

		@Override
		public synchronized boolean tryMarkSent(String eventId, String workerId, Instant sentAt) {
			if (failSent) {
				return false;
			}
			Entry entry = entries.get(eventId);
			if (entry == null || entry.status != OutboxStatus.PROCESSING || !workerId.equals(entry.worker)) {
				return false;
			}
			entry.status = OutboxStatus.SENT;
			return true;
		}

		@Override
		public void markRetry(String eventId, String workerId, int count, Instant nextRetryAt, String error) {
			throw new AssertionError("Unexpected retry");
		}

		@Override
		public void markDead(String eventId, String workerId, int count, String error) {
			throw new AssertionError("Unexpected dead letter");
		}

		private static final class Entry {
			final OutboxEvent event;
			OutboxStatus status;
			String worker;
			Instant lockedAt;

			Entry(OutboxEvent event) {
				this.event = event;
				this.status = event.status();
			}

			OutboxEvent processingEvent() {
				return new OutboxEvent(event.id(), event.topic(), event.tag(), event.aggregateType(), event.aggregateId(),
					event.tenantId(), event.payload(), event.headers(), OutboxStatus.PROCESSING, event.retryCount(),
					event.nextRetryAt(), event.createdAt(), event.lastError());
			}
		}
	}
}
