package com.mugsun.core.cloud.sentinel;

import com.alibaba.csp.sentinel.adapter.spring.webmvc_v6x.callback.BlockExceptionHandler;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import com.alibaba.csp.sentinel.slots.block.flow.FlowException;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowException;
import com.alibaba.csp.sentinel.slots.system.SystemBlockException;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Sentinel 统一限流熔断响应处理器：
 * <ul>
 * <li>按具体 {@link BlockException} 子类映射非空中文提示键，避免 {@code FlowException.getMessage()} 为 {@code null} 时响应文案缺失；</li>
 * <li>依据请求头 {@code Accept-Language} 经 {@link I18n} 自动翻译为对应语言；</li>
 * <li>返回 HTTP {@code 429 Too Many Requests}、标准 {@code Retry-After} 响应头及 Jackson 3 序列化的 {@link R} JSON 体。</li>
 * </ul>
 */
public class MugsunBlockExceptionHandler implements BlockExceptionHandler {

	/** 限流默认提示文案键 */
	public static final String MSG_FLOW = "请求过于频繁，请稍后再试";
	/** 熔断降级默认提示文案键 */
	public static final String MSG_DEGRADE = "服务暂时不可用，请稍后再试";
	/** 热点参数限流默认提示文案键 */
	public static final String MSG_PARAM_FLOW = "热点参数访问过于频繁，请稍后再试";
	/** 系统保护限流默认提示文案键 */
	public static final String MSG_SYSTEM = "系统负载过高，请稍后再试";
	/** 授权规则拦截默认提示文案键 */
	public static final String MSG_AUTHORITY = "没有访问权限";
	/** 兜底限流提示文案键 */
	public static final String MSG_DEFAULT = "请求已被限流，请稍后再试";

	private final JsonMapper jsonMapper;
	private final int retryAfterSeconds;

	/**
	 * 创建统一限流熔断处理器（默认 {@code Retry-After: 1} 秒）。
	 *
	 * @param jsonMapper Jackson 3 映射器；为 {@code null} 时使用默认实例
	 */
	public MugsunBlockExceptionHandler(JsonMapper jsonMapper) {
		this(jsonMapper, 1);
	}

	/**
	 * 创建统一限流熔断处理器。
	 *
	 * @param jsonMapper        Jackson 3 映射器；为 {@code null} 时使用默认实例
	 * @param retryAfterSeconds {@code Retry-After} 响应头秒数；{@code <= 0} 时不写该响应头
	 */
	public MugsunBlockExceptionHandler(JsonMapper jsonMapper, int retryAfterSeconds) {
		this.jsonMapper = jsonMapper == null ? JsonMapper.builder().build() : jsonMapper;
		this.retryAfterSeconds = retryAfterSeconds;
	}

	@Override
	public void handle(HttpServletRequest request, HttpServletResponse response, String resourceName, BlockException e)
			throws Exception {
		Locale locale = I18n.negotiate(request != null ? request.getHeader(HttpHeaders.ACCEPT_LANGUAGE) : null);
		String message = I18n.translate(locale, resolveMessageKey(e));

		R<Void> body = R.fail(message);
		body.setCode(HttpStatus.TOO_MANY_REQUESTS.value());

		response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.setContentType(MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
		if (retryAfterSeconds > 0) {
			response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
		}
		response.getWriter().write(jsonMapper.writeValueAsString(body));
		response.getWriter().flush();
	}

	static String resolveMessageKey(BlockException e) {
		if (e instanceof ParamFlowException) {
			return MSG_PARAM_FLOW;
		}
		if (e instanceof FlowException) {
			return MSG_FLOW;
		}
		if (e instanceof DegradeException) {
			return MSG_DEGRADE;
		}
		if (e instanceof SystemBlockException) {
			return MSG_SYSTEM;
		}
		if (e instanceof AuthorityException) {
			return MSG_AUTHORITY;
		}
		return MSG_DEFAULT;
	}
}
