package com.mugsun.core.cloud.sentinel;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.mugsun.core.cloud.config.MugsunCloudAutoConfiguration;
import com.mugsun.core.cloud.feign.MugsunFallbackFactory;
import com.mugsun.core.tool.api.R;
import feign.Client;
import feign.Feign;
import feign.FeignException;
import feign.Request;
import feign.RequestLine;
import feign.Response;
import feign.Target;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FallbackFactory;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.FeignClientFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link MugsunFallbackFactory} 默认降级与 {@link MugsunFeignSentinel} Sentinel 整合。
 */
@DisplayName("MugsunFallbackFactory 与 MugsunFeignSentinel 测试")
class MugsunFallbackFactoryAndSentinelTest {

	interface SampleClient {
		@RequestLine("GET /items")
		List<String> list();

		@RequestLine("GET /collection")
		Collection<String> collection();

		@RequestLine("GET /set")
		Set<String> set();

		@RequestLine("GET /map")
		Map<String, Object> map();

		@RequestLine("GET /opt")
		Optional<String> optional();

		@RequestLine("GET /r")
		R<String> result();

		@RequestLine("GET /count")
		int count();

		@RequestLine("GET /flag")
		boolean flag();

		@RequestLine("GET /ping")
		void ping();

		@RequestLine("GET /raw")
		String raw();
	}

	@FeignClient(name = "demo-service", fallbackFactory = ExplicitFallbackFactory.class)
	interface ExplicitFallbackClient {
		@RequestLine("GET /echo")
		String echo();
	}

	static class ExplicitFallbackFactory implements FallbackFactory<ExplicitFallbackClient> {
		@Override
		public ExplicitFallbackClient create(Throwable cause) {
			return () -> "explicit-fallback:" + cause.getClass().getSimpleName();
		}
	}

	@AfterEach
	void clearSentinelRules() {
		FlowRuleManager.loadRules(Collections.emptyList());
	}

	@Test
	@DisplayName("MugsunFallbackFactory 按返回类型安全降级，非 FeignException 与空消息均返回非空 R.fail")
	void defaultFallbackHandlesAllReturnTypes() {
		Target.HardCodedTarget<SampleClient> target = new Target.HardCodedTarget<>(
			SampleClient.class, "demo-service", "http://demo-service");
		MugsunFallbackFactory<SampleClient> factory = new MugsunFallbackFactory<>(target, JsonMapper.builder().build());

		SampleClient proxy = factory.create(new RuntimeException((String) null));
		assertThat(proxy.list()).isEmpty();
		assertThat(proxy.collection()).isEmpty();
		assertThat(proxy.set()).isEmpty();
		assertThat(proxy.map()).isEmpty();
		assertThat(proxy.optional()).isEmpty();
		assertThat(proxy.count()).isZero();
		assertThat(proxy.flag()).isFalse();
		assertThat(proxy.raw()).isNull();
		proxy.ping();

		R<String> r = proxy.result();
		assertThat(r.getCode()).isEqualTo(500);
		assertThat(r.isSuccess()).isFalse();
		assertThat(r.getMsg()).isEqualTo("RuntimeException");

		assertThat(proxy.toString()).contains("SampleClient$Fallback(demo-service)");
		assertThat(proxy.equals(proxy)).isTrue();
	}

	@Test
	@DisplayName("MugsunFallbackFactory 能用 Jackson 3 解析下游 FeignException 中的 R JSON 体")
	void defaultFallbackParsesDownstreamRPayload() {
		Target.HardCodedTarget<SampleClient> target = new Target.HardCodedTarget<>(
			SampleClient.class, "demo-service", "http://demo-service");
		MugsunFallbackFactory<SampleClient> factory = new MugsunFallbackFactory<>(target, JsonMapper.builder().build());

		Request req = Request.create(Request.HttpMethod.GET, "http://demo-service/r",
			Map.of(), null, StandardCharsets.UTF_8, null);
		byte[] body = "{\"code\":403,\"success\":false,\"msg\":\"下游权限拒绝\"}".getBytes(StandardCharsets.UTF_8);
		FeignException ex = new FeignException.Forbidden("forbidden", req, body, Map.of());

		R<String> r = factory.create(ex).result();
		assertThat(r.getCode()).isEqualTo(403);
		assertThat(r.isSuccess()).isFalse();
		assertThat(r.getMsg()).isEqualTo("下游权限拒绝");
	}

	@Test
	@DisplayName("MugsunFeignSentinel 正常放行、Sentinel 限流自动走默认降级、显式 fallbackFactory 优先")
	void feignSentinelNormalAndBlockedFallback() {
		Client okClient = (request, options) -> Response.builder()
			.status(200)
			.reason("OK")
			.request(request)
			.headers(Map.of("Content-Type", List.of("text/plain")))
			.body("ok-body", StandardCharsets.UTF_8)
			.build();

		SampleClient client = MugsunFeignSentinel.builder(JsonMapper.builder().build())
			.client(okClient)
			.target(SampleClient.class, "http://demo-service");

		// 正常请求走通
		assertThat(client.raw()).isEqualTo("ok-body");

		// 施加 0 QPS Sentinel 流控规则，触发 BlockException → 默认 MugsunFallbackFactory 降级
		FlowRule rule = new FlowRule("GET:http://demo-service/r");
		rule.setGrade(RuleConstant.FLOW_GRADE_QPS);
		rule.setCount(0);
		FlowRuleManager.loadRules(List.of(rule));

		R<String> blocked = client.result();
		assertThat(blocked.isSuccess()).isFalse();
		assertThat(blocked.getCode()).isEqualTo(500);
		assertThat(blocked.getMsg()).isNotBlank();

		// 显式 fallbackFactory：优先于默认 MugsunFallbackFactory
		Client failingClient = (request, options) -> {
			throw new IOException("connection refused");
		};
		FeignClientFactory feignClientFactory = mock(FeignClientFactory.class);
		when(feignClientFactory.getInstance("demo-service", ExplicitFallbackFactory.class))
			.thenReturn(new ExplicitFallbackFactory());

		try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
			ctx.registerBean(FeignClientFactory.class, () -> feignClientFactory);
			ctx.refresh();

			MugsunFeignSentinel.Builder builder = MugsunFeignSentinel.builder(JsonMapper.builder().build());
			builder.setApplicationContext(ctx);
			ExplicitFallbackClient explicit = builder
				.client(failingClient)
				.target(ExplicitFallbackClient.class, "http://demo-service");

			assertThat(explicit.echo()).startsWith("explicit-fallback:");
		}
	}

	@Test
	@DisplayName("feign.sentinel.enabled=true 时自动装配 MugsunFeignSentinel.Builder 原型 Bean")
	void autoConfiguresPrototypeFeignSentinelBuilder() {
		ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunCloudAutoConfiguration.class));

		runner.run(ctx -> assertThat(ctx).doesNotHaveBean(Feign.Builder.class));

		runner.withPropertyValues("feign.sentinel.enabled=true")
			.run(ctx -> {
				assertThat(ctx).hasSingleBean(Feign.Builder.class);
				Feign.Builder first = ctx.getBean(Feign.Builder.class);
				Feign.Builder second = ctx.getBean(Feign.Builder.class);
				assertThat(first).isInstanceOf(MugsunFeignSentinel.Builder.class);
				assertThat(first).isNotSameAs(second);
			});
	}
}
