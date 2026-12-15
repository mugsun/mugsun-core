package com.mugsun.core.trace.client;

import com.mugsun.core.trace.TraceSegment;
import com.mugsun.core.trace.W3cTraceContext;
import org.springframework.core.Ordered;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;

/**
 * 出站传播拦截器：RestClient/RestTemplate 发请求前，从当前线程 MDC 派生本段，
 * 写 {@code X-Trace-Id} 与 {@code traceparent} 两个头（rpc 版 {@code InnerClient} 的出站口径）。
 *
 * <p>当前没有链路上下文（MDC 里没有合法编号）时不写任何头、不另起一条链路。
 * 调用方已显式设了 {@code traceparent} 的不覆盖（给手动传播留口子）。
 * 排在拦截器链最前（{@link Ordered}），与 mugsun-starter-http 的拦截器链天然衔接：
 * http starter 从容器收集 {@code ClientHttpRequestInterceptor} 类型的 Bean，本拦截器也在其中；
 * 不用 http starter 时直接把本类加进 {@code RestClient.Builder.requestInterceptors(...)} 即可。
 */
public class TracePropagationClientInterceptor implements ClientHttpRequestInterceptor, Ordered {

	/** 排在拦截器链最前：保证业务自定义拦截器看到的请求已带链路头 */
	public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

	@Override
	public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
		throws IOException {
		TraceSegment segment = TraceSegment.fromMdc();
		if (segment != null) {
			request.getHeaders().set(W3cTraceContext.HEADER_TRACE_ID, segment.traceId());
			if (request.getHeaders().getFirst(W3cTraceContext.TRACEPARENT_HEADER) == null) {
				request.getHeaders().set(W3cTraceContext.TRACEPARENT_HEADER, segment.toTraceparent());
			}
		}
		return execution.execute(request, body);
	}

	@Override
	public int getOrder() {
		return ORDER;
	}
}
