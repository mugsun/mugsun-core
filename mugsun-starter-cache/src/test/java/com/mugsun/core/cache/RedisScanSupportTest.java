package com.mugsun.core.cache;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedisScanSupportTest {

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	@SuppressWarnings("unchecked")
	private Cursor<String> results(String... keys) {
		var iterator = List.of(keys).iterator();
		Cursor<String> cursor = mock(Cursor.class);
		when(cursor.hasNext()).thenAnswer(call -> iterator.hasNext());
		when(cursor.next()).thenAnswer(call -> iterator.next());
		when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
		return cursor;
	}

	@Test
	void capStopsBeforeAnotherCursorReadAndFlushesPartialBatch() {
		var cursor = results("a", "b", "c", "d", "e", "f");
		var batches = new ArrayList<List<String>>();
		RedisScanSupport.scan(redis, "*", 2, 5L, batches::add);
		assertThat(batches).containsExactly(List.of("a", "b"), List.of("c", "d"), List.of("e"));
		verify(cursor, times(5)).next();
		verify(cursor, times(5)).hasNext();
		verify(cursor).close();
	}

	@Test
	void emptyScanClosesWithoutCallingConsumer() {
		var cursor = results();
		RedisScanSupport.scan(redis, "*", batch -> { throw new AssertionError("empty batch"); });
		verify(cursor).close();
	}

	@Test
	void consumerFailureClosesCursorAndPropagates() {
		var cursor = results("a", "b");
		var failure = new IllegalStateException("consumer");
		assertThatThrownBy(() -> RedisScanSupport.scan(redis, "*", 1, batch -> { throw failure; }))
			.isSameAs(failure);
		verify(cursor).close();
		verify(cursor).next();
	}

	@Test
	void listOverloadsRespectLimitAndPreserveOrderAndDuplicates() {
		var cursor = results("a", "b", "a");
		assertThat(RedisScanSupport.scanKeys(redis, "*", 1, 2)).containsExactly("a", "b");
		verify(cursor).close();
		results("a", "b", "a");
		assertThat(RedisScanSupport.scanKeys(redis, "*", 1)).containsExactly("a", "b", "a");
		results("a", "b", "a");
		assertThat(RedisScanSupport.scanKeys(redis, "*")).containsExactly("a", "b", "a");
		results("a", "b", "a");
		assertThat(RedisScanSupport.scan(redis, "*")).containsExactly("a", "b", "a");
	}

	@Test
	void partialBatchFailureClosesCursor() {
		var cursor = results("a");
		var failure = new IllegalStateException("partial");
		assertThatThrownBy(() -> RedisScanSupport.scan(redis, "*", 10, 1L, batch -> { throw failure; }))
			.isSameAs(failure);
		verify(cursor).close();
		verify(cursor).next();
	}

	@Test
	void zeroCapSkipsRedisAndInvalidBoundsFailFast() {
		assertThatThrownBy(() -> RedisScanSupport.scan(null, "*", 2, 0L, batch -> {}))
			.isInstanceOf(NullPointerException.class).hasMessage("redis");
		assertThatThrownBy(() -> RedisScanSupport.scan(redis, null, 2, 0L, batch -> {}))
			.isInstanceOf(NullPointerException.class).hasMessage("pattern");
		assertThatThrownBy(() -> RedisScanSupport.scan(redis, "*", 2, 0L, null))
			.isInstanceOf(NullPointerException.class).hasMessage("batchConsumer");
		assertThatThrownBy(() -> RedisScanSupport.scan(redis, "*", -1, 3L, batch -> {}))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(RedisScanSupport.scanKeys(redis, "*", 2, 0)).isEmpty();
		assertThatThrownBy(() -> RedisScanSupport.scanKeys(redis, "*", 0))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RedisScanSupport.scanKeys(redis, "*", 1, -1))
			.isInstanceOf(IllegalArgumentException.class);
		verifyNoInteractions(redis);
	}
}
