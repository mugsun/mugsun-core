package com.mugsun.core.cloud.sentinel;

import com.alibaba.csp.sentinel.adapter.spring.webmvc_v6x.callback.BlockExceptionHandler;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import com.alibaba.csp.sentinel.slots.block.flow.FlowException;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowException;
import com.alibaba.csp.sentinel.slots.system.SystemBlockException;
import com.mugsun.core.cloud.config.MugsunCloudAutoConfiguration;
import com.mugsun.core.i18n.config.MugsunI18nAutoConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.MessageSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@link MugsunBlockExceptionHandler} 为各类 {@link BlockException} 输出非空多语言 429 JSON 与 Retry-After 响应头。
 */
@DisplayName("Sentinel 统一 429 多语言限流响应 MugsunBlockExceptionHandler 测试")
class MugsunBlockExceptionHandlerTest {

	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	record BlockCase(BlockException exception, String expectedZh, String expectedEn) {
	}

	static Stream<BlockCase> blockCases() {
		return Stream.of(
			// FlowException(ruleLimitApp) 的 getMessage() 为 null，验证响应 msg 非空
			new BlockCase(new FlowException("default"), MugsunBlockExceptionHandler.MSG_FLOW,
				"Too many requests. Please try again later."),
			new BlockCase(new DegradeException("default"), MugsunBlockExceptionHandler.MSG_DEGRADE,
				"Service temporarily unavailable. Please try again later."),
			new BlockCase(new ParamFlowException("res", "arg"), MugsunBlockExceptionHandler.MSG_PARAM_FLOW,
				"Hot parameter requests are too frequent. Please try again later."),
			new BlockCase(new SystemBlockException("res", "load"), MugsunBlockExceptionHandler.MSG_SYSTEM,
				"System load is too high. Please try again later."),
			new BlockCase(new AuthorityException("default"), MugsunBlockExceptionHandler.MSG_AUTHORITY,
				"Access denied")
		);
	}

	@ParameterizedTest
	@MethodSource("blockCases")
	@DisplayName("五类 BlockException 均输出 429 + Retry-After + 非空中英文多语言 JSON R")
	void returnsLocalizedNonNull429JsonWithRetryAfter(BlockCase tc) {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
				MessageSourceAutoConfiguration.class,
				MugsunI18nAutoConfiguration.class,
				MugsunCloudAutoConfiguration.class))
			.withPropertyValues("mugsun.cloud.sentinel.retry-after-seconds=3")
			.run(context -> {
				assertThat(context).hasSingleBean(BlockExceptionHandler.class);
				BlockExceptionHandler handler = context.getBean(BlockExceptionHandler.class);

				// 中文请求（默认）
				MockHttpServletRequest zhReq = new MockHttpServletRequest("GET", "/api/orders");
				MockHttpServletResponse zhResp = new MockHttpServletResponse();
				handler.handle(zhReq, zhResp, "/api/orders", tc.exception());

				assertThat(zhResp.getStatus()).isEqualTo(429);
				assertThat(zhResp.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("3");
				assertThat(zhResp.getContentType()).startsWith("application/json");
				JsonNode zhBody = jsonMapper.readTree(zhResp.getContentAsString());
				assertThat(zhBody.path("code").asInt()).isEqualTo(429);
				assertThat(zhBody.path("success").asBoolean()).isFalse();
				assertThat(zhBody.path("msg").asString()).isEqualTo(tc.expectedZh());

				// 英文请求
				MockHttpServletRequest enReq = new MockHttpServletRequest("GET", "/api/orders");
				enReq.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9");
				MockHttpServletResponse enResp = new MockHttpServletResponse();
				handler.handle(enReq, enResp, "/api/orders", tc.exception());

				assertThat(enResp.getStatus()).isEqualTo(429);
				JsonNode enBody = jsonMapper.readTree(enResp.getContentAsString());
				assertThat(enBody.path("msg").asString()).isEqualTo(tc.expectedEn());
			});
	}

	@Test
	@DisplayName("非 Web 应用不装配 BlockExceptionHandler；支持通过配置关闭或自定义 Bean 覆盖")
	void conditionalRegistrationAndRetryAfterDisabled() throws Exception {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunCloudAutoConfiguration.class))
			.run(ctx -> assertThat(ctx).doesNotHaveBean(BlockExceptionHandler.class));

		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunCloudAutoConfiguration.class))
			.withPropertyValues("mugsun.cloud.sentinel.block-handler-enabled=false")
			.run(ctx -> assertThat(ctx).doesNotHaveBean(BlockExceptionHandler.class));

		MugsunBlockExceptionHandler noRetryHeader = new MugsunBlockExceptionHandler(jsonMapper, 0);
		MockHttpServletResponse resp = new MockHttpServletResponse();
		noRetryHeader.handle(new MockHttpServletRequest(), resp, "r", new FlowException("app"));
		assertThat(resp.getStatus()).isEqualTo(429);
		assertThat(resp.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
	}
}
