package com.mugsun.core.trace.config;

import com.mugsun.core.trace.TraceObservations;
import com.mugsun.core.trace.TraceSegment;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.IdGenerator;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 隔离 OpenTelemetry 与 Micrometer Tracing 类引用的 OTLP 链路桥接实现：
 * 将 {@link TraceObservations} 注入的 W3C {@link TraceSegment}（与 MDC / 结构化日志同源）
 * 无损映射到 OpenTelemetry Span 的 {@code traceId}/{@code spanId}/{@code parentSpanId}。
 */
final class OtlpSegmentTracingSupport {

	private OtlpSegmentTracingSupport() {
	}

	/**
	 * 线程隔离 ID 生成器：仅在 {@link SegmentTracingObservationHandler} 创建绑定 {@link TraceSegment} 的 Span 时
	 * 复用 W3C {@code traceId}/{@code spanId}，其余子 Span 走标准随机 ID 生成器。
	 */
	static final class SegmentAwareIdGenerator implements IdGenerator {

		static final SegmentAwareIdGenerator INSTANCE = new SegmentAwareIdGenerator();
		private static final IdGenerator RANDOM = IdGenerator.random();
		private static final ThreadLocal<TraceSegment> CURRENT_SEGMENT = new ThreadLocal<>();

		private SegmentAwareIdGenerator() {
		}

		@Override
		public String generateSpanId() {
			TraceSegment segment = CURRENT_SEGMENT.get();
			if (segment != null && SpanId.isValid(segment.spanId())) {
				return segment.spanId();
			}
			return RANDOM.generateSpanId();
		}

		@Override
		public String generateTraceId() {
			TraceSegment segment = CURRENT_SEGMENT.get();
			if (segment != null && TraceId.isValid(segment.traceId())) {
				return segment.traceId();
			}
			return RANDOM.generateTraceId();
		}

		static void bind(TraceSegment segment) {
			CURRENT_SEGMENT.set(segment);
		}

		static void clear() {
			CURRENT_SEGMENT.remove();
		}
	}

	/**
	 * 扩展 {@link DefaultTracingObservationHandler}：对携带 {@link TraceSegment} 的 Observation 精确保留
	 * W3C {@code traceId}/{@code spanId}/{@code parentSpanId}，普通 Observation 沿用父类默认追踪语义。
	 */
	static final class SegmentTracingObservationHandler extends DefaultTracingObservationHandler {

		private static final String OTEL_SPAN_KEY = SegmentTracingObservationHandler.class.getName() + ".span";
		private static final String OTEL_SCOPES_KEY = SegmentTracingObservationHandler.class.getName() + ".scopes";

		private final io.opentelemetry.api.trace.Tracer otelTracer;

		SegmentTracingObservationHandler(Tracer micrometerTracer, io.opentelemetry.api.trace.Tracer otelTracer) {
			super(micrometerTracer);
			this.otelTracer = otelTracer;
		}

		@Override
		public void onStart(Observation.Context context) {
			TraceSegment segment = context.get(TraceSegment.class);
			if (segment == null) {
				super.onStart(context);
				return;
			}
			String spanName = context.getContextualName() != null && !context.getContextualName().isBlank()
				? context.getContextualName()
				: (context.getName() != null ? context.getName() : TraceObservations.SERVER_OBSERVATION_NAME);
			SpanKind kind = TraceObservations.CLIENT_OBSERVATION_NAME.equals(context.getName())
				? SpanKind.CLIENT
				: SpanKind.SERVER;
			SpanBuilder builder = otelTracer.spanBuilder(spanName).setSpanKind(kind);
			if (segment.parentSpanId() != null
				&& TraceId.isValid(segment.traceId())
				&& SpanId.isValid(segment.parentSpanId())) {
				TraceFlags flags = segment.sampled() ? TraceFlags.getSampled() : TraceFlags.getDefault();
				SpanContext remoteParent = SpanContext.createFromRemoteParent(
					segment.traceId(), segment.parentSpanId(), flags, TraceState.getDefault());
				builder.setParent(Context.root().with(Span.wrap(remoteParent)));
			} else {
				builder.setNoParent();
			}
			SegmentAwareIdGenerator.bind(segment);
			Span span;
			try {
				span = builder.startSpan();
			} finally {
				SegmentAwareIdGenerator.clear();
			}
			span.setAttribute("mugsun.trace_id", segment.traceId());
			span.setAttribute("mugsun.span_id", segment.spanId());
			if (segment.parentSpanId() != null) {
				span.setAttribute("mugsun.parent_span_id", segment.parentSpanId());
			}
			for (KeyValue kv : context.getLowCardinalityKeyValues()) {
				span.setAttribute(kv.getKey(), kv.getValue());
			}
			context.put(OTEL_SPAN_KEY, span);
			// 同一 Observation 可在不同线程打开作用域。各线程只关闭自己打开的 Scope。
			context.put(OTEL_SCOPES_KEY, ThreadLocal.<Deque<Scope>>withInitial(ArrayDeque::new));
		}

		@Override
		public void onScopeOpened(Observation.Context context) {
			ThreadLocal<Deque<Scope>> scopes = context.get(OTEL_SCOPES_KEY);
			if (scopes == null) {
				super.onScopeOpened(context);
				return;
			}
			Span span = context.get(OTEL_SPAN_KEY);
			if (span != null) {
				scopes.get().push(span.makeCurrent());
			}
		}

		@Override
		public void onScopeClosed(Observation.Context context) {
			// 同步 Mono 的 doFinally 可能已经停止观察并移除了 span，作用域仍需按栈退出。
			ThreadLocal<Deque<Scope>> scopes = context.get(OTEL_SCOPES_KEY);
			if (scopes == null) {
				super.onScopeClosed(context);
				return;
			}
			Deque<Scope> stack = scopes.get();
			try {
				if (!stack.isEmpty()) {
					stack.pop().close();
				}
			} finally {
				if (stack.isEmpty()) {
					scopes.remove();
				}
			}
		}

		@Override
		public void onError(Observation.Context context) {
			Span span = context.get(OTEL_SPAN_KEY);
			if (span == null) {
				super.onError(context);
				return;
			}
			Throwable error = context.getError();
			if (error != null) {
				span.recordException(error);
				String msg = error.getMessage();
				span.setStatus(StatusCode.ERROR,
					msg == null || msg.isBlank() ? error.getClass().getSimpleName() : msg);
			}
		}

		@Override
		public void onStop(Observation.Context context) {
			Object removed = context.remove(OTEL_SPAN_KEY);
			if (!(removed instanceof Span span)) {
				super.onStop(context);
				return;
			}
			for (KeyValue kv : context.getLowCardinalityKeyValues()) {
				span.setAttribute(kv.getKey(), kv.getValue());
			}
			span.end();
		}
	}
}
