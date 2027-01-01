package com.mugsun.core.tx.outbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxStoreBinaryCompatibilityTest {

	// git tag v1.1.0：保留原有方法描述符和唯一的 default 方法。
	private static final String V110 = """
		package com.mugsun.core.tx.outbox;
		import java.time.Instant;
		import java.util.List;
		public interface OutboxStore {
			void insert(OutboxEvent event);
			List<OutboxEvent> claimBatch(String workerId, int limit, Instant now);
			void markSent(String eventId, String workerId, Instant sentAt);
			void markRetry(String eventId, String workerId, int nextRetryCount, Instant nextRetryAt, String error);
			void markDead(String eventId, String workerId, int retryCount, String error);
			int resetStaleProcessing(Instant staleBefore, Instant now);
			default int resetStaleProcessing(Instant staleBefore, Instant now, int maxRetries) {
				return resetStaleProcessing(staleBefore, now);
			}
		}
		""";

	private static final String IMPLEMENTATION = """
		package fixture;
		import com.mugsun.core.tx.outbox.*;
		import java.time.Instant;
		import java.util.List;
		public final class LegacyStore implements OutboxStore {
			private final List<String> calls;
			private OutboxEvent event;
			public LegacyStore(List<String> calls) { this.calls = calls; }
			public void insert(OutboxEvent event) { this.event = event; }
			public List<OutboxEvent> claimBatch(String workerId, int limit, Instant now) {
				return event == null || event.nextRetryAt().isAfter(now) ? List.of() : List.of(event);
			}
			public void markSent(String id, String worker, Instant at) {
				calls.add("sent-" + id);
				event = null;
			}
			public void markRetry(String id, String worker, int count, Instant at, String error) {
				calls.add("retry-" + id + "-" + count);
				event = new OutboxEvent(id, event.topic(), "", "", "", "", event.payload(), event.headers(),
					OutboxStatus.PENDING, count, at, event.createdAt(), error);
			}
			public void markDead(String id, String worker, int count, String error) {
				calls.add("dead-" + id + "-" + count);
				event = null;
			}
			public int resetStaleProcessing(Instant before, Instant now) { return 0; }
		}
		""";

	@Test
	void separatelyCompiledLegacyImplementationLinksToModernRelay(@TempDir Path work) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("JDK compiler").isNotNull();
		Path api = Files.createDirectory(work.resolve("old-api"));
		Path impl = Files.createDirectory(work.resolve("implementation"));
		Path events = Path.of(OutboxEvent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		compile(compiler, api, events.toString(), Files.writeString(work.resolve("OutboxStore.java"), V110));
		// 编译时旧接口在依赖路径的首位。运行时完全移除该路径，防止加载旧接口而误报通过。
		compile(compiler, impl, api + File.pathSeparator + events,
			Files.writeString(work.resolve("LegacyStore.java"), IMPLEMENTATION));
		assertThat(impl.resolve("com/mugsun/core/tx/outbox/OutboxStore.class")).doesNotExist();
		try (var loader = new URLClassLoader(new URL[]{impl.toUri().toURL()}, OutboxStore.class.getClassLoader())) {
			Class<?> type = loader.loadClass("fixture.LegacyStore");
			assertThat(type.getClassLoader()).isSameAs(loader);
			assertThat(type.getInterfaces()).containsExactly(OutboxStore.class);
			assertThat(loader.loadClass(OutboxStore.class.getName())).isSameAs(OutboxStore.class);
			List<String> calls = new ArrayList<>();
			OutboxStore legacy = (OutboxStore) type.getConstructor(List.class).newInstance(calls);
			runLifecycle(legacy, calls);
		}
	}

	private static void compile(JavaCompiler compiler, Path destination, String classpath, Path source) {
		assertThat(compiler.run(null, null, null, "-proc:none", "--release", "25",
			"-classpath", classpath, "-d", destination.toString(), source.toString())).isZero();
	}

	private static void runLifecycle(OutboxStore store, List<String> calls) {
		var clock = new OutboxRelayTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
		OutboxPublisher publisher = event -> {
			calls.add("publish-" + event.id());
			if ("c".equals(event.id()) || ("b".equals(event.id()) && event.retryCount() == 0)) {
				throw new IllegalStateException("offline");
			}
		};
		try (var relay = new OutboxRelay(store, publisher, "w", 1, 1, 50, 1000, 1000, clock)) {
			for (String id : List.of("a", "b", "c")) {
				store.insert(new OutboxEvent(id, "t", "", "", "", "", "{}", Map.of(),
					OutboxStatus.PENDING, 0, clock.instant(), clock.instant(), ""));
				assertThat(relay.pollOnce()).isEqualTo(id.equals("a") ? 1 : 0);
				assertThat(relay.pollOnce()).isZero();
				clock.advanceMillis(50);
				assertThat(relay.pollOnce()).isEqualTo(id.equals("b") ? 1 : 0);
			}
			assertThat(relay.ackFailureCount()).isZero();
		}
		assertThat(calls).containsExactly("publish-a", "sent-a",
			"publish-b", "retry-b-1", "publish-b", "sent-b",
			"publish-c", "retry-c-1", "publish-c", "dead-c-2");
	}
}
