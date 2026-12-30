package com.mugsun.core.mq.transport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 不依赖 Docker，精确注入建组、补组与线程退出故障。 */
@SuppressWarnings("unchecked")
class RedisStreamWorkerTest {

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final StreamOperations<String, Object, Object> streams = mock(StreamOperations.class);
	private final RedisStreamMqTransport transport = new RedisStreamMqTransport(redis,
		new RedisStreamMqTransport.Options(0, "group", "worker", 1, 100, 1, 0, 100, 1, ":dlq"));
	private final BlockingQueue<Thread> readers = new LinkedBlockingQueue<>();
	private final List<Boolean> interruptedStates = new CopyOnWriteArrayList<>();

	@AfterEach
	void close() {
		transport.close();
	}

	@Test
	void retriesCreationAndMissingGroupOnTheSameWorkerAndAcknowledges() throws Exception {
		List<Thread> creators = new CopyOnWriteArrayList<>();
		List<Long> times = new CopyOnWriteArrayList<>();
		doAnswer(invocation -> {
			creators.add(Thread.currentThread());
			times.add(System.nanoTime());
			return switch (creators.size()) {
				case 1, 2, 4 -> throw new IllegalStateException("temporarily unavailable");
				case 3 -> throw new IllegalStateException("BUSYGROUP");
				default -> "OK";
			};
		}).when(redis).execute(any(RedisCallback.class));
		when(redis.opsForStream()).thenReturn(streams);
		AtomicInteger reads = new AtomicInteger();
		RecordId id = RecordId.of("1-0");
		var record = MapRecord.create("orders", Map.<Object, Object>of("payload", "paid")).withId(id);
		doAnswer(invocation -> switch (reads.incrementAndGet()) {
			case 1 -> throw new IllegalStateException("read failed", new IllegalStateException("NOGROUP"));
			case 2 -> List.of(record);
			default -> blockRead();
		}).when(streams).read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset[].class));

		List<String> delivered = new CopyOnWriteArrayList<>();
		transport.subscribe("orders", message -> delivered.add(message.payload()));
		transport.start();
		Thread worker = awaitReader();
		assertThat(transport.isRunning()).isTrue();
		assertThat(creators).containsExactly(Thread.currentThread(), worker, worker, worker, worker);
		for (int i = 2; i < times.size(); i++) {
			assertThat(times.get(i) - times.get(i - 1)).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(150));
		}
		assertThat(delivered).containsExactly("paid");
		verify(streams).acknowledge("orders", "group", id);
	}

	@Test
	void interruptedWorkerIsReplacedButStoppedWorkersStayStopped() throws Exception {
		when(redis.opsForStream()).thenReturn(streams);
		doAnswer(invocation -> blockRead()).when(streams)
			.read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset[].class));
		transport.subscribe("orders", message -> { });
		transport.start();
		Thread first = awaitReader();
		transport.start();
		transport.subscribe("orders", message -> { });
		first.interrupt();
		Thread replacement = awaitReader();
		first.join(2000);
		assertThat(first.isAlive()).isFalse();
		assertThat(interruptedStates).containsExactly(true);
		assertThat(replacement).isNotSameAs(first);
		assertThat(transport.isRunning()).isTrue();
		assertThat(transport.areWorkersHealthy()).isTrue();
		transport.stop();
		assertThat(replacement.isAlive()).isFalse();
		assertThat(transport.isRunning()).isFalse();
		assertThat(transport.areWorkersHealthy()).isFalse();
		assertThat(readers).isEmpty();
		transport.start();
		assertThat(awaitReader()).isNotSameAs(replacement);
		assertThat(transport.isRunning()).isTrue();
	}

	@Test
	void lateExitAfterRestartCannotConsumeOrRemoveTheNewWorker() throws Exception {
		when(redis.opsForStream()).thenReturn(streams);
		AtomicInteger reads = new AtomicInteger();
		AtomicInteger deliveries = new AtomicInteger();
		doAnswer(invocation -> {
			if (reads.incrementAndGet() == 1) {
				readers.add(Thread.currentThread());
				transport.stop();
				Thread.interrupted(); // 模拟驱动吞掉中断后才返回上一轮结果
				transport.start();
				return List.of(MapRecord.create("orders", Map.of("payload", "stale")).withId(RecordId.of("1-0")));
			}
			return blockRead();
		}).when(streams).read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset[].class));
		transport.subscribe("orders", message -> deliveries.incrementAndGet());
		transport.start();
		Thread old = awaitReader();
		Thread current = awaitReader();
		old.join(2000);
		assertThat(old.isAlive()).isFalse();
		assertThat(transport.isRunning()).isTrue();
		assertThat(deliveries.get()).isZero();
		transport.stop();
		assertThat(current.isAlive()).isFalse();
		assertThat(reads.get()).isEqualTo(2);
	}

	@Test
	void springStopsAnInterruptedWorkerBeforeItCanRespawn() throws Exception {
		Object gate = new Object();
		when(redis.opsForStream()).thenReturn(streams);
		doAnswer(invocation -> {
			readers.add(Thread.currentThread());
			// 等待监视器不会清除中断标志，固定住“已中断但还未退出”的窗口。
			synchronized (gate) {
				return List.of();
			}
		}).when(streams).read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset[].class));
		transport.subscribe("orders", message -> { });
		try (var context = new GenericApplicationContext()) {
			context.registerBean(RedisStreamMqTransport.class, () -> transport);
			Thread worker;
			boolean runningBeforeStop;
			synchronized (gate) {
				context.refresh();
				worker = awaitReader();
				worker.interrupt();
				runningBeforeStop = transport.isRunning();
				assertThat(transport.areWorkersHealthy()).isFalse();
				context.stop();
			}
			worker.join(2000);
			assertThat(worker.isAlive()).isFalse();
			assertThat(context.isRunning()).isFalse();
			assertThat(transport.isRunning()).isFalse();
			assertThat(readers).isEmpty();
			assertThat(runningBeforeStop).isTrue();
		}
	}

	private enum RestartAt { PENDING, CLAIM, CONSUMER, BEFORE_ACK, RETRY, EXHAUSTION, DLQ_WRITE }

	private static final RecordId ORPHAN = RecordId.of("2-0");

	private void stubOrphan(RestartAt phase) {
		when(redis.opsForStream()).thenReturn(streams);
		PendingMessage orphan = new PendingMessage(ORPHAN, Consumer.from("group", "old"), Duration.ofSeconds(2), 1);
		doAnswer(invocation -> {
			if (phase == RestartAt.PENDING) {
				restartDuringOperation();
			}
			return new PendingMessages("group", List.of(orphan));
		}).when(streams).pending("orders", "group", Range.unbounded(), 1);
		doAnswer(invocation -> {
			if (phase == RestartAt.CLAIM) {
				restartDuringOperation();
			}
			return List.of(MapRecord.create("orders", Map.of("payload", "orphan")).withId(ORPHAN));
		}).when(streams).claim("orders", "group", "worker", Duration.ofMillis(100), ORPHAN);
	}

	private void restartDuringOperation() {
		readers.add(Thread.currentThread());
		transport.stop();
		Thread.interrupted(); // 阻塞调用吞掉中断，返回上一轮结果
		transport.start();
	}

	@ParameterizedTest
	@EnumSource(RestartAt.class)
	void restartFencesBackgroundReclaimThroughCompletion(RestartAt phase) throws Exception {
		stubOrphan(phase);
		AtomicInteger reads = new AtomicInteger();
		doAnswer(invocation -> {
			if (reads.incrementAndGet() == 1) {
				Thread.sleep(10); // 跨过 1ms 认领间隔
				return List.of();
			}
			return blockRead();
		}).when(streams).read(any(Consumer.class), any(StreamReadOptions.class), any(StreamOffset[].class));
		doAnswer(invocation -> {
			if (phase == RestartAt.DLQ_WRITE) {
				restartDuringOperation();
			}
			return RecordId.of("3-0");
		}).when(streams).add(any(MapRecord.class));
		AtomicInteger calls = new AtomicInteger();
		AtomicInteger following = new AtomicInteger();
		transport.subscribe("orders", message -> {
			int call = calls.incrementAndGet();
			if ((call == 1 && (phase == RestartAt.CONSUMER || phase == RestartAt.RETRY))
				|| (call == 2 && phase == RestartAt.EXHAUSTION)) {
				restartDuringOperation();
			}
			if (phase == RestartAt.RETRY || phase == RestartAt.EXHAUSTION || phase == RestartAt.DLQ_WRITE) {
				throw new IllegalStateException("consumer failed");
			}
		});
		transport.subscribe("orders", message -> {
			following.incrementAndGet();
			if (phase == RestartAt.BEFORE_ACK) {
				restartDuringOperation();
			}
		});
		transport.start();
		Thread old = awaitReader();
		Thread current = awaitReader();
		old.join(2000);
		assertThat(old.isAlive()).isFalse();
		assertThat(current.isAlive()).isTrue();
		assertThat(transport.isRunning()).isTrue();
		assertThat(calls.get()).isEqualTo(switch (phase) {
			case PENDING, CLAIM -> 0;
			case CONSUMER, BEFORE_ACK, RETRY -> 1;
			case EXHAUSTION, DLQ_WRITE -> 2;
		});
		assertThat(following.get()).isEqualTo(phase == RestartAt.BEFORE_ACK ? 1 : 0);
		verify(streams, times(phase == RestartAt.PENDING ? 0 : 1))
			.claim("orders", "group", "worker", Duration.ofMillis(100), ORPHAN);
		verify(streams, times(phase == RestartAt.DLQ_WRITE ? 1 : 0)).add(any(MapRecord.class));
		verify(streams, never()).acknowledge("orders", "group", ORPHAN);
	}

	@Test
	void manualReclaimWorksBeforeStart() {
		stubOrphan(null);
		AtomicInteger deliveries = new AtomicInteger();
		transport.subscribe("orders", message -> deliveries.incrementAndGet());
		assertThat(transport.reclaimPendingOnce("orders", "group")).isOne();
		assertThat(deliveries.get()).isOne();
		verify(streams).acknowledge("orders", "group", ORPHAN);
		assertThat(transport.isRunning()).isFalse();
	}

	@Test
	void stopInterruptsGroupCreationBackoff() throws Exception {
		Thread caller = Thread.currentThread();
		doAnswer(invocation -> {
			if (Thread.currentThread() != caller) {
				readers.add(Thread.currentThread());
				throw new IllegalStateException("offline");
			}
			return "OK";
		}).when(redis).execute(any(RedisCallback.class));
		transport.subscribe("orders", message -> { });
		transport.start();
		Thread worker = awaitReader();
		await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(2, TimeUnit.SECONDS)
			.until(() -> worker.getState() == Thread.State.TIMED_WAITING);
		transport.stop();
		assertThat(worker.isAlive()).isFalse();
		assertThat(transport.isRunning()).isFalse();
		assertThat(readers).allMatch(reader -> reader == worker);
	}

	@Test
	void trimAckedOnlyFallsBackToApproximateMaxLenWhenZombieGroupStallsStream() {
		when(redis.opsForStream()).thenReturn(streams);
		RedisStreamMqTransport capped = new RedisStreamMqTransport(redis,
			new RedisStreamMqTransport.Options(100, "group", "worker", 1, 100, 1, 0, 100, 1, ":dlq"));
		try {
			when(streams.size("orders")).thenReturn(1500L, 1500L);
			when(streams.groups("orders")).thenReturn(null);
			capped.trimAckedOnly("orders");
			verify(streams).trim("orders", 1000L, true);
		} finally {
			capped.close();
		}
	}

	private Thread awaitReader() throws InterruptedException {
		Thread thread = readers.poll(5, TimeUnit.SECONDS);
		assertThat(thread).as("消费线程进入 Redis 操作").isNotNull();
		return thread;
	}

	private List<?> blockRead() {
		readers.add(Thread.currentThread());
		try {
			new CountDownLatch(1).await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			interruptedStates.add(transport.isRunning());
		}
		return List.of();
	}
}
