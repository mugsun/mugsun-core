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
import java.util.function.BooleanSupplier;

/**
 * 基于 Redis Stream 消费组的分布式消息传输实现：
 * <ul>
 *   <li>生产端使用 {@code XADD} 持久化写入，超阈值时仅裁剪「所有消费组均已确认」的记录前缀（见 {@code trimAckedOnly}）；</li>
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
	private volatile boolean running;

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
	 * 安全裁剪：优先按各消费组最小未确认/已投递位点执行 {@code XTRIM MINID}，绝不误删正常积压的未确认消息；
	 * 同时设置近似硬顶 {@code MAXLEN ~}（{@code max(maxLen * 10, 1000)}）兜底，防止已下线或僵尸消费组长期停滞锁死
	 * {@code MINID} 导致 Redis 内存 OOM。裁剪异常仅记日志，绝不影响发送主流程。
	 */
	void trimAckedOnly(String topic) {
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
			long hardCap = hardTrimCap(options.maxLen());
			var groups = redis.opsForStream().groups(topic);
			if (groups != null && !groups.isEmpty()) {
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
			}
			if (size > hardCap) {
				Long afterMinId = redis.opsForStream().size(topic);
				if (afterMinId == null || afterMinId > hardCap) {
					log.warn("Redis Stream 超过安全硬顶（疑似存在僵尸或严重滞后消费组），启用近似 MAXLEN 兜底裁剪：topic={} size={} hardCap={}",
						topic, afterMinId == null ? size : afterMinId, hardCap);
					redis.opsForStream().trim(topic, hardCap, true);
				}
			}
		} catch (RuntimeException e) {
			log.warn("Redis Stream 安全裁剪失败（不影响发送）：topic={} err={}", topic, e.getMessage());
		}
	}

	static long hardTrimCap(long maxLen) {
		long scaled = maxLen > Long.MAX_VALUE / 10L ? Long.MAX_VALUE : maxLen * 10L;
		return Math.max(scaled, 1000L);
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
		// 保留 start 前即可手动认领的语义；暂时断连时由后台线程接手建组。
		try {
			ensureGroupExists(topic, effectiveGroup);
		} catch (RuntimeException e) {
			log.warn("Redis Stream 订阅建组失败，消费线程将重试：topic={} group={} err={}",
				topic, effectiveGroup, e.getMessage());
		}
		startWorkerIfAbsent(key);
	}

	/** 立即尝试认领一次超时未确认消息（主要供运维触发与集成测试验证） */
	public int reclaimPendingOnce(String topic, String group) {
		String effectiveGroup = (group == null || group.isBlank()) ? options.defaultGroup() : group.trim();
		SubscriptionKey key = new SubscriptionKey(topic, effectiveGroup);
		List<MqConsumer> consumers = subscriptions.get(key);
		if (consumers == null || consumers.isEmpty()) {
			return 0;
		}
		// 运维手动认领不属于后台轮询线程，允许在 start 前独立执行。
		return reclaimPending(key, consumers, () -> true);
	}

	@Override
	public synchronized void start() {
		running = true;
		subscriptions.keySet().forEach(this::startWorkerIfAbsent);
	}

	@Override
	public void stop() {
		List<Thread> stopping;
		synchronized (this) {
			running = false;
			stopping = List.copyOf(workers.values());
			workers.clear();
			stopping.forEach(Thread::interrupt);
		}
		// 退出清理也需要生命周期锁，不能持锁等待。
		for (Thread thread : stopping) {
			if (thread == Thread.currentThread()) {
				continue;
			}
			try {
				thread.join(Math.min(options.pollBlockMs() + 1000L, 3000L));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
	}

	/** Spring 按此状态决定是否调用 stop，中断或补建期间仍需接收停机通知。 */
	@Override
	public boolean isRunning() {
		return running;
	}

	/** 运行中且每个订阅都有存活、未中断的工作线程。不代表 Redis 连通。 */
	public synchronized boolean areWorkersHealthy() {
		return running && subscriptions.keySet().stream().allMatch(key -> {
			Thread worker = workers.get(key);
			return worker != null && worker.isAlive() && !worker.isInterrupted();
		});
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

	private synchronized void startWorkerIfAbsent(SubscriptionKey key) {
		if (!running || workers.containsKey(key)) {
			return;
		}
		startWorker(key, false);
	}

	/** 仅在生命周期锁内调用。连续意外退出时，新线程也先退避，避免反复空转建线程。 */
	private void startWorker(SubscriptionKey key, boolean restarting) {
		Thread thread = new Thread(() -> {
			try {
				if (!restarting || backoff()) {
					pollLoop(key);
				}
			} finally {
				workerExited(key);
			}
		}, "mugsun-mq-" + key.group() + "-" + options.consumerName());
		thread.setDaemon(true);
		workers.put(key, thread);
		try {
			thread.start();
		} catch (RuntimeException | Error failure) {
			workers.remove(key, thread);
			throw failure;
		}
		log.info("Redis Stream 消费线程已启动：topic={} group={} consumer={}", key.topic(), key.group(), options.consumerName());
	}

	private synchronized void workerExited(SubscriptionKey key) {
		// stop 后可能已重新 start，旧线程不得删掉新线程的登记。
		if (workers.remove(key, Thread.currentThread()) && running) {
			log.warn("Redis Stream 消费线程意外退出，重新启动：topic={} group={}", key.topic(), key.group());
			startWorker(key, true);
		}
	}

	private boolean backoff() {
		return sleepQuietly(Math.min(Math.max(options.retryDelayMs(), 200L), 2000L));
	}

	private boolean isCurrentWorker(SubscriptionKey key) {
		return running && workers.get(key) == Thread.currentThread() && !Thread.currentThread().isInterrupted();
	}

	private void pollLoop(SubscriptionKey key) {
		// stop/start 可在阻塞调用期间完成，驱动也可能清除中断标志。始终核对线程登记。
		BooleanSupplier active = () -> isCurrentWorker(key);
		boolean needsGroup = true;
		long lastClaimAt = System.nanoTime();
		long claimIntervalNs = options.claimIntervalMs() > 0 ? options.claimIntervalMs() * 1_000_000L : Long.MAX_VALUE;
		while (active.getAsBoolean()) {
			try {
				if (needsGroup) {
					ensureGroupExists(key.topic(), key.group());
					needsGroup = false;
					if (!active.getAsBoolean()) {
						break;
					}
				}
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
						if (!active.getAsBoolean()) {
							break;
						}
						processRecord(key, record, consumers, active);
					}
				}
				if (active.getAsBoolean() && options.claimIntervalMs() > 0
					&& (System.nanoTime() - lastClaimAt) >= claimIntervalNs) {
					reclaimPending(key, consumers, active);
					lastClaimAt = System.nanoTime();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			} catch (RuntimeException e) {
				if (!active.getAsBoolean()) {
					break;
				}
				// 缺组时下一轮才补建；建组本身失败也必须留在同一退避循环内。
				needsGroup = needsGroup || containsMessage(e, "NOGROUP");
				log.warn("Redis Stream 消费轮询异常，稍后重试：topic={} group={} err={}",
					key.topic(), key.group(), e.getMessage());
				if (!backoff()) {
					break;
				}
			}
		}
	}

	private int reclaimPending(SubscriptionKey key, List<MqConsumer> consumers, BooleanSupplier active) {
		PendingMessages pending = redis.opsForStream()
			.pending(key.topic(), key.group(), Range.unbounded(), options.pollBatchSize());
		if (!active.getAsBoolean() || pending == null || pending.isEmpty()) {
			return 0;
		}
		int reclaimed = 0;
		Duration minIdle = Duration.ofMillis(options.claimIdleMs());
		for (PendingMessage pm : pending) {
			if (!active.getAsBoolean()) {
				break;
			}
			if (pm.getElapsedTimeSinceLastDelivery().toMillis() < options.claimIdleMs()) {
				continue;
			}
			List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
				key.topic(), key.group(), options.consumerName(), minIdle, pm.getId());
			if (claimed != null) {
				for (MapRecord<String, Object, Object> record : claimed) {
					if (!active.getAsBoolean()) {
						return reclaimed;
					}
					processRecord(key, record, consumers, active);
					reclaimed++;
				}
			}
		}
		return reclaimed;
	}

	private void processRecord(SubscriptionKey key, MapRecord<String, Object, Object> record,
							   List<MqConsumer> consumers, BooleanSupplier active) {
		MqMessage message = fromRecord(key, record);
		int attempts = 0;
		// 同一条消息挂多个监听器时逐个记完成：某个失败重试整段时，已成功的别再跑一遍（副作用会重复）
		java.util.Set<Integer> doneConsumers = new java.util.HashSet<>();
		while (active.getAsBoolean()) {
			attempts++;
			try {
				for (int i = 0; i < consumers.size(); i++) {
					if (doneConsumers.contains(i)) {
						continue;
					}
					if (!active.getAsBoolean()) {
						return;
					}
					consumers.get(i).onMessage(message);
					doneConsumers.add(i);
				}
				if (active.getAsBoolean()) {
					redis.opsForStream().acknowledge(key.topic(), key.group(), record.getId());
				}
				return;
			} catch (RuntimeException ex) {
				if (!active.getAsBoolean()) {
					return;
				}
				if (attempts > options.maxRetries()) {
					sendToDlqAndAck(key, record, ex, active);
					return;
				}
				long delay = options.retryDelayMs() * attempts;
				log.warn("MQ 消费失败准备重试（第 {}/{} 次）：topic={} group={} recordId={} err={}",
					attempts, options.maxRetries(), key.topic(), key.group(), record.getId().getValue(), ex.getMessage());
				if (delay > 0 && !sleepQuietly(delay)) {
					return;
				}
			}
		}
	}

	private void sendToDlqAndAck(SubscriptionKey key, MapRecord<String, Object, Object> record,
								 RuntimeException failure, BooleanSupplier active) {
		String dlqKey = dlqTopic(key.topic());
		Map<String, String> dlqFields = new LinkedHashMap<>();
		record.getValue().forEach((k, v) -> dlqFields.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
		dlqFields.put("dlq:originalRecordId", record.getId().getValue());
		dlqFields.put("dlq:group", key.group());
		dlqFields.put("dlq:consumer", options.consumerName());
		dlqFields.put("dlq:failedAt", String.valueOf(System.currentTimeMillis()));
		dlqFields.put("dlq:errorType", failure.getClass().getName());
		dlqFields.put("dlq:error", Objects.toString(failure.getMessage(), ""));

		if (!active.getAsBoolean()) {
			return;
		}
		redis.opsForStream().add(StreamRecords.string(dlqFields).withStreamKey(dlqKey));
		if (options.maxLen() > 0 && active.getAsBoolean()) {
			redis.opsForStream().trim(dlqKey, options.maxLen(), true);
		}
		if (!active.getAsBoolean()) {
			return;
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
