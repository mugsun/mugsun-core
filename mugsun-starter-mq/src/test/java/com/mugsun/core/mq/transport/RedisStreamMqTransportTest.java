package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.annotation.MqListener;
import com.mugsun.core.mq.broadcast.RedisPubSubBroadcaster;
import com.mugsun.core.mq.config.MqListenerRegistrar;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 拿真的 Redis 验证 Stream 消费组、同组竞争消费、重试入死信、宕机消息 XCLAIM 认领和 Pub/Sub 集群广播。
 * 没有 Docker 的机器自动跳过。
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Redis Stream 消费组与 Pub/Sub 广播（真的 Redis）")
class RedisStreamMqTransportTest {

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
		.withExposedPorts(6379);

	private static LettuceConnectionFactory connectionFactory;
	private static StringRedisTemplate redis;

	@BeforeAll
	static void connect() {
		connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
		connectionFactory.afterPropertiesSet();
		redis = new StringRedisTemplate(connectionFactory);
	}

	@AfterAll
	static void disconnect() {
		if (connectionFactory != null) {
			connectionFactory.destroy();
		}
	}

	@Test
	@DisplayName("跨实例消费组：生产端只写 XADD，独立消费端 XREADGROUP 消费并 XACK，Pending 清零")
	void produceAndConsumeAcrossInstances() throws Exception {
		String topic = "test:mq:" + UUID.randomUUID();
		String group = "g-basic";
		RedisStreamMqTransport producer = new RedisStreamMqTransport(redis, opts(group, "producer", 2, 20));
		RedisStreamMqTransport consumer = new RedisStreamMqTransport(redis, opts(group, "consumer-1", 2, 20));
		List<MqMessage> received = new CopyOnWriteArrayList<>();
		CountDownLatch latch = new CountDownLatch(1);
		try {
			consumer.subscribe(topic, group, msg -> {
				received.add(msg);
				latch.countDown();
			});
			consumer.start();

			String id = producer.send(MqMessage.of(topic, "{\"orderId\":42}").withTag("created").withHeader("tenant", "t1"));
			assertThat(id).isNotBlank();
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(received).hasSize(1);
			MqMessage got = received.get(0);
			assertThat(got.payload()).isEqualTo("{\"orderId\":42}");
			assertThat(got.tag()).isEqualTo("created");
			assertThat(got.headers()).containsEntry("tenant", "t1");
			assertThat(got.headers()).containsKey(RedisStreamMqTransport.HEADER_STREAM_RECORD_ID);

			// XACK 完成后 Pending 归零
			awaitZeroPending(topic, group);
		} finally {
			consumer.close();
			producer.close();
		}
	}

	@Test
	@DisplayName("制表符监听器先读取并确认后，空格监听器仍能收到之前的空格消息")
	void whitespaceTagsDoNotCompeteAcrossRegistrars() throws Exception {
		String prefix = "test:mq:" + UUID.randomUUID() + ":";
		String topic = prefix + "orders";
		List<String> received = new CopyOnWriteArrayList<>();
		CountDownLatch tabReceived = new CountDownLatch(1);
		CountDownLatch spaceReceived = new CountDownLatch(1);
		Object tab = new Object() {
			@MqListener(topic = "orders", tag = "\t")
			public void onTab(MqMessage message) {
				received.add("tab:" + message.payload());
				tabReceived.countDown();
			}
		};
		Object space = new Object() {
			@MqListener(topic = "orders", tag = " ")
			public void onSpace(MqMessage message) {
				received.add("space:" + message.payload());
				spaceReceived.countDown();
			}
		};
		try (var first = new RedisStreamMqTransport(redis, opts("default", "tab", 1, 10));
			 var second = new RedisStreamMqTransport(redis, opts("default", "space", 1, 10))) {
			MqTemplate producer = new MqTemplate(first, prefix);
			new MqListenerRegistrar(new StaticListableBeanFactory(Map.of("tab", tab)), producer)
				.afterSingletonsInstantiated();
			new MqListenerRegistrar(new StaticListableBeanFactory(Map.of("space", space)), new MqTemplate(second, prefix))
				.afterSingletonsInstantiated();
			first.start();
			producer.send("orders", " ", "first");
			producer.send("orders", "\t", "second");
			assertThat(tabReceived.await(5, TimeUnit.SECONDS)).isTrue();
			awaitZeroPending(topic, MqListenerRegistrar.tagGroup("\t"));
			second.start();
			assertThat(spaceReceived.await(5, TimeUnit.SECONDS)).isTrue();
			awaitZeroPending(topic, MqListenerRegistrar.tagGroup(" "));
			assertThat(received).containsExactly("tab:second", "space:first");
		}
	}

	@Test
	@DisplayName("同组多实例竞争消费：20 条消息由两个实例分担处理，不重不漏")
	void competingConsumersNoDuplicate() throws Exception {
		String topic = "test:mq:" + UUID.randomUUID();
		String group = "g-compete";
		RedisStreamMqTransport producer = new RedisStreamMqTransport(redis, opts(group, "pub", 1, 10));
		RedisStreamMqTransport nodeA = new RedisStreamMqTransport(redis, opts(group, "node-a", 1, 10));
		RedisStreamMqTransport nodeB = new RedisStreamMqTransport(redis, opts(group, "node-b", 1, 10));
		Set<String> seen = ConcurrentHashMap.newKeySet();
		AtomicInteger totalCalls = new AtomicInteger();
		CountDownLatch latch = new CountDownLatch(20);
		try {
			nodeA.subscribe(topic, group, msg -> {
				seen.add(msg.payload());
				totalCalls.incrementAndGet();
				latch.countDown();
			});
			nodeB.subscribe(topic, group, msg -> {
				seen.add(msg.payload());
				totalCalls.incrementAndGet();
				latch.countDown();
			});
			nodeA.start();
			nodeB.start();

			for (int i = 0; i < 20; i++) {
				producer.send(MqMessage.of(topic, "item-" + i));
			}

			assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
			// 给一点缓冲确认没有重复投递
			Thread.sleep(200);
			assertThat(totalCalls.get()).isEqualTo(20);
			assertThat(seen).hasSize(20);
			awaitZeroPending(topic, group);
		} finally {
			nodeA.close();
			nodeB.close();
			producer.close();
		}
	}

	@Test
	@DisplayName("消费失败重试耗尽后自动转入死信流并确认原消息")
	void retriesExhaustedRoutesToDlq() throws Exception {
		String topic = "test:mq:" + UUID.randomUUID();
		String group = "g-dlq";
		RedisStreamMqTransport transport = new RedisStreamMqTransport(redis, opts(group, "c-fail", 2, 20));
		AtomicInteger attempts = new AtomicInteger();
		CountDownLatch exhausted = new CountDownLatch(3); // 首次 + 2 次重试
		try {
			transport.subscribe(topic, group, msg -> {
				attempts.incrementAndGet();
				exhausted.countDown();
				throw new IllegalStateException("boom-dlq");
			});
			transport.start();

			transport.send(MqMessage.of(topic, "poison-pill"));
			assertThat(exhausted.await(10, TimeUnit.SECONDS)).isTrue();

			// 等死信流写入并 ACK
			String dlqKey = transport.dlqTopic(topic);
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			List<MapRecord<String, Object, Object>> dlqRecords = List.of();
			while (System.nanoTime() < deadline) {
				dlqRecords = redis.opsForStream().range(dlqKey, Range.unbounded());
				if (dlqRecords != null && !dlqRecords.isEmpty()) {
					break;
				}
				Thread.sleep(30);
			}
			assertThat(attempts.get()).isEqualTo(3);
			assertThat(dlqRecords).hasSize(1);
			Map<Object, Object> fields = dlqRecords.get(0).getValue();
			assertThat(fields.get("payload")).isEqualTo("poison-pill");
			assertThat(fields.get("dlq:error")).isEqualTo("boom-dlq");
			assertThat(fields.get("dlq:group")).isEqualTo(group);
			awaitZeroPending(topic, group);
		} finally {
			transport.close();
		}
	}

	@Test
	@DisplayName("宕机消费者遗留的未确认消息，超时后被同组健康节点 XCLAIM 认领并成功处理")
	void pendingReclaimRescuesOrphanedMessage() throws Exception {
		String topic = "test:mq:" + UUID.randomUUID();
		String group = "g-reclaim";
		RedisStreamMqTransport.Options survivorOpts = new RedisStreamMqTransport.Options(
			1000, group, "survivor", 8, 100, 1, 10, 150, 200, ":dlq");
		RedisStreamMqTransport survivor = new RedisStreamMqTransport(redis, survivorOpts);
		List<String> rescued = new CopyOnWriteArrayList<>();
		CountDownLatch latch = new CountDownLatch(1);
		try {
			// 先注册订阅建组（暂不 start survivor，模拟崩溃节点先读走一条但不 ACK）
			survivor.subscribe(topic, group, msg -> {
				rescued.add(msg.payload());
				latch.countDown();
			});
			survivor.send(MqMessage.of(topic, "orphan-job"));

			// 模拟已崩溃节点 dead-node 读出消息但未 ACK
			@SuppressWarnings("unchecked")
			List<MapRecord<String, Object, Object>> stolen = redis.opsForStream().read(
				Consumer.from(group, "dead-node"),
				StreamReadOptions.empty().count(1),
				StreamOffset.create(topic, ReadOffset.lastConsumed()));
			assertThat(stolen).hasSize(1);

			// 超过 claimIdleMs(150ms) 后启动 survivor 自动认领
			Thread.sleep(250);
			survivor.start();

			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(rescued).containsExactly("orphan-job");
			awaitZeroPending(topic, group);
		} finally {
			survivor.close();
		}
	}

	@Test
	@DisplayName("Redis Pub/Sub 集群广播：两个独立节点同时收到频道事件")
	void pubSubBroadcastReachesAllSubscribers() throws Exception {
		String channel = "cache-evict-" + UUID.randomUUID();
		RedisPubSubBroadcaster node1 = new RedisPubSubBroadcaster(redis, "test:bc:");
		RedisPubSubBroadcaster node2 = new RedisPubSubBroadcaster(redis, "test:bc:");
		List<String> got1 = new CopyOnWriteArrayList<>();
		List<String> got2 = new CopyOnWriteArrayList<>();
		CountDownLatch latch = new CountDownLatch(2);
		try {
			node1.subscribe(channel, payload -> {
				got1.add(payload);
				latch.countDown();
			});
			node2.subscribe(channel, payload -> {
				got2.add(payload);
				latch.countDown();
			});
			node1.start();
			node2.start();
			// 给 Lettuce SUBSCRIBE 握手一点时间
			Thread.sleep(200);

			node1.publish(channel, "tenant:000000:v2");

			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(got1).containsExactly("tenant:000000:v2");
			assertThat(got2).containsExactly("tenant:000000:v2");
		} finally {
			node1.close();
			node2.close();
		}
	}

	private static RedisStreamMqTransport.Options opts(String group, String consumer, int maxRetries, long retryDelayMs) {
		return new RedisStreamMqTransport.Options(
			1000, group, consumer, 8, 100, maxRetries, retryDelayMs, 60_000, 0, ":dlq");
	}

	private static void awaitZeroPending(String topic, String group) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			PendingMessages pending = redis.opsForStream().pending(topic, group, Range.unbounded(), 10);
			if (pending == null || pending.isEmpty()) {
				return;
			}
			Thread.sleep(30);
		}
		PendingMessages remaining = redis.opsForStream().pending(topic, group, Range.unbounded(), 10);
		assertThat(remaining).isEmpty();
	}
}
