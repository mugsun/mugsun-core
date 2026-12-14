package com.mugsun.core.mq.transport;

import com.mugsun.core.mq.message.MqMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Redis Stream 消费组的分布式消息传输实现：
 * <ul>
 *   <li>生产端使用 {@code XADD} 持久化写入，超阈值时只裁「所有组都已确认」的记录前缀（见 {@code trimAckedOnly}），不再伪造本机同步回调；</li>
 *   <li>消费端按 {@code (topic, group)} 自动建组（{@code XGROUP CREATE ... MKSTREAM}）并通过后台线程 {@code XREADGROUP} 竞争消费；</li>
 *   <li>消费成功执行 {@code XACK}；失败按配置重试，耗尽后写入死信流（{@code <topic><dlqSuffix>}）并确认原消息防阻塞；</li>
 *   <li>周期执行 {@code XPENDING}/{@code XCLAIM} 接管宕机节点遗留的超时未确认消息。</li>
 * </ul>
 */
public class RedisStreamMqTransport implements MqTransport, SmartLifecycle, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(RedisStreamMqTransport.class);

	public static final String HEADER_STREAM_RECORD_ID = "x-stream-record-id";
	public static final String HEADER_CONSUMER_GROUP = "x-mq-group";

	/** 消费组与轮询策略参数 */
	public record Options(
		long maxLen,
		String defaultGroup,
		String consumerName,
		int pollBatchSize,
		long pollBlockMs,
		int maxRetries,
		long retryDelayMs,
		long claimIdleMs,
		long claimIntervalMs,
		String dlqSuffix
	) {

		public Options {
			defaultGroup = (defaultGroup == null || defaultGroup.isBlank()) ? "mugsun-default" : defaultGroup.trim();
			consumerName = (consumerName == null || consumerName.isBlank())
				? "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
				: consumerName.trim();
			pollBatchSize = Math.max(1, pollBatchSize);
			pollBlockMs = Math.max(50L, pollBlockMs);
			maxRetries = Math.max(0, maxRetries);
			retryDelayMs = Math.max(0L, retryDelayMs);
			claimIdleMs = Math.max(100L, claimIdleMs);
			dlqSuffix = (dlqSuffix == null || dlqSuffix.isBlank()) ? ":dlq" : dlqSuffix;
		}

		public static Options defaults(long maxLen) {
			return new Options(maxLen, "mugsun-default", "", 16, 1000L, 3, 200L, 60_000L, 10_000L, ":dlq");
		}
	}

	private record SubscriptionKey(String topic, String group) {
	}

	private final StringRedisTemplate redis;
	private final Options options;
	private final Map<SubscriptionKey, List<MqConsumer>> subscriptions = new ConcurrentHashMap<>();
	private final Map<SubscriptionKey, Thread> workers = new ConcurrentHashMap<>();
	private final AtomicBoolean running = new AtomicBoolean(false);

	public RedisStreamMqTransport(StringRedisTemplate redis, long maxLen) {
		this(redis, Options.defaults(maxLen));
	}

	public RedisStreamMqTransport(StringRedisTemplate redis, Options options) {
		this.redis = Objects.requireNonNull(redis, "redis must not be null");
		this.options = Objects.requireNonNull(options, "options must not be null");
	}

	public String consumerName() {
		return options.consumerName();
	}

	public String dlqTopic(String topic) {
		return topic + options.dlqSuffix();
	}

	@Override
	public String send(MqMessage message) {
		Objects.requireNonNull(message, "message must not be null");
		Map<String, String> fields = toFields(message);
		RecordId recordId = redis.opsForStream().add(StreamRecords.string(fields).withStreamKey(message.topic()));
		if (options.maxLen() > 0) {
			trimAckedOnly(message.topic());
		}
		return recordId != null ? recordId.getValue() : message.id();
	}

	/** 上次安全裁剪尝试时刻（纳秒，按 topic）：消费滞后时每条 send 都全量算阈值太贵，节流到 5 秒一次 */
	private final Map<String, Long> lastTrimAttemptNanos = new ConcurrentHashMap<>();

	/**
	 * 安全裁剪：只删「所有消费组都已确认」的记录前缀，绝不按固定长度裁未确认消息。
	 * 此前每次 XADD 后按 MAXLEN 近似裁，消费者停掉或积压超阈值时最老的未确认消息被直接删掉、不进死信。
	 * 阈值 = 各组（最早未确认 id；无未确认则最后投递 id）的最小值，XTRIM MINID 只删小于阈值的记录；
	 * 没有任何消费组时不裁（还没人能确认）。裁剪失败只记日志，绝不让辅助动作拖垮发送。
	 * maxLen 自此只是触发阈值：积压时流可以超过它——正确性优先于长度上限，滞留的未确认消息靠接管/死信流程收口。
	 */
	private void trimAckedOnly(String topic) {
		try {
			Long size = redis.opsForStream().size(topic);
			if (size == null || size <= options.maxLen()) {
				return;
			}
			long now = System.nanoTime();
			Long last = lastTrimAttemptNanos.get(topic);
			if (last != null && now - last < java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
				return;
			}
			lastTrimAttemptNanos.put(topic, now);
			var groups = redis.opsForStream().groups(topic);
			if (groups == null || groups.isEmpty()) {
				return;
			}
			RecordId threshold = null;
			for (var group : groups) {
				RecordId candidate;
				var summary = redis.opsForStream().pending(topic, group.groupName());
				if (summary != null && summary.getTotalPendingMessages() > 0) {
					candidate = summary.minRecordId();
				} else if (group.lastDeliveredId() != null) {
					candidate = RecordId.of(group.lastDeliveredId());
				} else {
					candidate = null;
				}
				if (candidate != null && (threshold == null || compareRecordId(candidate, threshold) < 0)) {
					threshold = candidate;
				}
			}
			if (threshold != null) {
				redis.opsForStream().trim(topic,
					org.springframework.data.redis.connection.RedisStreamCommands.XTrimOptions.of(
						org.springframework.data.redis.connection.RedisStreamCommands.TrimOptions.minId(threshold)));
			}
		} catch (RuntimeException e) {
			log.warn("Redis Stream 安全裁剪失败（不影响发送）：topic={} err={}", topic, e.getMessage());
		}
	}

	private static int compareRecordId(RecordId a, RecordId b) {
		int byTime = Long.compare(a.getTimestamp(), b.getTimestamp());
		return byTime != 0 ? byTime : Long.compare(a.getSequence(), b.getSequence());
	}

	@Override
	public void subscribe(String topic, MqConsumer consumer) {
		subscribe(topic, options.defaultGroup(), consumer);
	}

	@Override
	public void subscribe(String topic, String group, MqConsumer consumer) {
		Objects.requireNonNull(consumer, "consumer must not be null");
		if (topic == null || topic.isBlank()) {
			throw new IllegalArgumentException("topic must not be blank");
		}
		String effectiveGroup = (group == null || group.isBlank()) ? options.defaultGroup() : group.trim();
		SubscriptionKey key = new SubscriptionKey(topic, effectiveGroup);
		subscriptions.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>()).add(consumer);
		ensureGroupExists(topic, effectiveGroup);
		if (running.get()) {
			startWorkerIfAbsent(key);
		}
	}

	/** 立即尝试认领一次超时未确认消息（主要供运维触发与集成测试验证） */
	public int reclaimPendingOnce(String topic, String group) {
		String effectiveGroup = (group == null || group.isBlank()) ? options.defaultGroup() : group.trim();
		SubscriptionKey key = new SubscriptionKey(topic, effectiveGroup);
		List<MqConsumer> consumers = subscriptions.get(key);
		if (consumers == null || consumers.isEmpty()) {
			return 0;
		}
		return reclaimPending(key, consumers);
	}

	@Override
	public void start() {
		if (running.compareAndSet(false, true)) {
			subscriptions.keySet().forEach(this::startWorkerIfAbsent);
		}
	}

	@Override
	public void stop() {
		if (running.compareAndSet(true, false)) {
			workers.values().forEach(Thread::interrupt);
			for (Thread thread : workers.values()) {
				try {
					thread.join(Math.min(options.pollBlockMs() + 1000L, 3000L));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}
			workers.clear();
		}
	}

	@Override
	public boolean isRunning() {
		return running.get();
	}

	@Override
	public int getPhase() {
		// 晚于常规业务 Bean 与 SmartInitializingSingleton 注册完成再启动轮询
		return Integer.MAX_VALUE - 1000;
	}

	@Override
	public void close() {
		stop();
	}

	private void startWorkerIfAbsent(SubscriptionKey key) {
		workers.computeIfAbsent(key, k -> {
			Thread thread = new Thread(() -> pollLoop(k), "mugsun-mq-" + k.group() + "-" + options.consumerName());
			thread.setDaemon(true);
			thread.start();
			log.info("Redis Stream 消费线程已启动：topic={} group={} consumer={}", k.topic(), k.group(), options.consumerName());
			return thread;
		});
	}

	private void pollLoop(SubscriptionKey key) {
		ensureGroupExists(key.topic(), key.group());
		long lastClaimAt = System.nanoTime();
		long claimIntervalNs = options.claimIntervalMs() > 0 ? options.claimIntervalMs() * 1_000_000L : Long.MAX_VALUE;
		while (running.get() && !Thread.currentThread().isInterrupted()) {
			try {
				List<MqConsumer> consumers = subscriptions.get(key);
				if (consumers == null || consumers.isEmpty()) {
					Thread.sleep(Math.min(options.pollBlockMs(), 200L));
					continue;
				}
				@SuppressWarnings("unchecked")
				List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
					Consumer.from(key.group(), options.consumerName()),
					StreamReadOptions.empty()
						.count(options.pollBatchSize())
						.block(Duration.ofMillis(options.pollBlockMs())),
					StreamOffset.create(key.topic(), ReadOffset.lastConsumed()));
				if (records != null && !records.isEmpty()) {
					for (MapRecord<String, Object, Object> record : records) {
						if (!running.get()) {
							break;
						}
						processRecord(key, record, consumers);
					}
				}
				if (options.claimIntervalMs() > 0 && (System.nanoTime() - lastClaimAt) >= claimIntervalNs) {
					reclaimPending(key, consumers);
					lastClaimAt = System.nanoTime();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			} catch (RuntimeException e) {
				if (!running.get() || Thread.currentThread().isInterrupted()) {
					break;
				}
				if (containsMessage(e, "NOGROUP")) {
					ensureGroupExists(key.topic(), key.group());
				} else {
					log.warn("Redis Stream 消费轮询异常，稍后重试：topic={} group={} err={}",
						key.topic(), key.group(), e.getMessage());
				}
				sleepQuietly(Math.min(Math.max(options.retryDelayMs(), 200L), 2000L));
			}
		}
	}

	private int reclaimPending(SubscriptionKey key, List<MqConsumer> consumers) {
		PendingMessages pending = redis.opsForStream()
			.pending(key.topic(), key.group(), Range.unbounded(), options.pollBatchSize());
		if (pending == null || pending.isEmpty()) {
			return 0;
		}
		int reclaimed = 0;
		Duration minIdle = Duration.ofMillis(options.claimIdleMs());
		for (PendingMessage pm : pending) {
			if (pm.getElapsedTimeSinceLastDelivery().toMillis() < options.claimIdleMs()) {
				continue;
			}
			List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
				key.topic(), key.group(), options.consumerName(), minIdle, pm.getId());
			if (claimed != null) {
				for (MapRecord<String, Object, Object> record : claimed) {
					processRecord(key, record, consumers);
					reclaimed++;
				}
			}
		}
		return reclaimed;
	}

	private void processRecord(SubscriptionKey key, MapRecord<String, Object, Object> record, List<MqConsumer> consumers) {
		MqMessage message = fromRecord(key, record);
		int attempts = 0;
		RuntimeException lastFailure = null;
		// 同一条消息挂多个监听器时逐个记完成：某个失败重试整段时，已成功的别再跑一遍（副作用会重复）
		java.util.Set<Integer> doneConsumers = new java.util.HashSet<>();
		while (attempts <= options.maxRetries()) {
			attempts++;
			try {
				for (int i = 0; i < consumers.size(); i++) {
					if (doneConsumers.contains(i)) {
						continue;
					}
					consumers.get(i).onMessage(message);
					doneConsumers.add(i);
				}
				redis.opsForStream().acknowledge(key.topic(), key.group(), record.getId());
				return;
			} catch (RuntimeException ex) {
				lastFailure = ex;
				if (attempts <= options.maxRetries()) {
					long delay = options.retryDelayMs() * attempts;
					log.warn("MQ 消费失败准备重试（第 {}/{} 次）：topic={} group={} recordId={} err={}",
						attempts, options.maxRetries(), key.topic(), key.group(), record.getId().getValue(), ex.getMessage());
					if (delay > 0 && !sleepQuietly(delay)) {
						return;
					}
				}
			}
		}
		sendToDlqAndAck(key, record, lastFailure);
	}

	private void sendToDlqAndAck(SubscriptionKey key, MapRecord<String, Object, Object> record, RuntimeException failure) {
		String dlqKey = dlqTopic(key.topic());
		Map<String, String> dlqFields = new LinkedHashMap<>();
		record.getValue().forEach((k, v) -> dlqFields.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
		dlqFields.put("dlq:originalRecordId", record.getId().getValue());
		dlqFields.put("dlq:group", key.group());
		dlqFields.put("dlq:consumer", options.consumerName());
		dlqFields.put("dlq:failedAt", String.valueOf(System.currentTimeMillis()));
		dlqFields.put("dlq:errorType", failure == null ? "Unknown" : failure.getClass().getName());
		dlqFields.put("dlq:error", failure == null || failure.getMessage() == null ? "" : failure.getMessage());

		redis.opsForStream().add(StreamRecords.string(dlqFields).withStreamKey(dlqKey));
		if (options.maxLen() > 0) {
			redis.opsForStream().trim(dlqKey, options.maxLen(), true);
		}
		redis.opsForStream().acknowledge(key.topic(), key.group(), record.getId());
		log.error("MQ 消息重试耗尽已转入死信流：topic={} dlq={} group={} recordId={}",
			key.topic(), dlqKey, key.group(), record.getId().getValue(), failure);
	}

	private void ensureGroupExists(String topic, String group) {
		try {
			redis.execute((RedisCallback<String>) connection -> connection.streamCommands().xGroupCreate(
				topic.getBytes(StandardCharsets.UTF_8), group, ReadOffset.from("0-0"), true));
		} catch (RuntimeException ex) {
			if (!containsMessage(ex, "BUSYGROUP")) {
				throw ex;
			}
		}
	}

	private static Map<String, String> toFields(MqMessage message) {
		Map<String, String> fields = new LinkedHashMap<>();
		fields.put("id", message.id());
		fields.put("topic", message.topic());
		fields.put("tag", message.tag());
		fields.put("key", message.key());
		fields.put("payload", message.payload());
		fields.put("timestamp", String.valueOf(message.timestamp()));
		message.headers().forEach((k, v) -> fields.put("h:" + k, v));
		return fields;
	}

	private static MqMessage fromRecord(SubscriptionKey key, MapRecord<String, Object, Object> record) {
		Map<Object, Object> raw = record.getValue();
		String id = stringValue(raw.get("id"), record.getId().getValue());
		String topic = stringValue(raw.get("topic"), key.topic());
		String tag = stringValue(raw.get("tag"), "");
		String msgKey = stringValue(raw.get("key"), "");
		String payload = stringValue(raw.get("payload"), "");
		long timestamp = parseLong(raw.get("timestamp"), System.currentTimeMillis());
		Map<String, String> headers = new LinkedHashMap<>();
		raw.forEach((k, v) -> {
			String ks = String.valueOf(k);
			if (ks.startsWith("h:") && v != null) {
				headers.put(ks.substring(2), String.valueOf(v));
			}
		});
		headers.put(HEADER_STREAM_RECORD_ID, record.getId().getValue());
		headers.put(HEADER_CONSUMER_GROUP, key.group());
		return new MqMessage(id, topic, tag, msgKey, payload, headers, timestamp);
	}

	private static String stringValue(Object val, String fallback) {
		return val == null ? fallback : String.valueOf(val);
	}

	private static long parseLong(Object val, long fallback) {
		if (val == null) {
			return fallback;
		}
		try {
			return Long.parseLong(String.valueOf(val));
		} catch (NumberFormatException ignored) {
			return fallback;
		}
	}

	private static boolean containsMessage(Throwable ex, String token) {
		Throwable cur = ex;
		while (cur != null) {
			String msg = cur.getMessage();
			if (msg != null && msg.contains(token)) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	private static boolean sleepQuietly(long ms) {
		try {
			Thread.sleep(ms);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}
}
