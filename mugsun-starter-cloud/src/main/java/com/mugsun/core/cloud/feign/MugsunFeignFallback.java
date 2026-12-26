package com.mugsun.core.cloud.feign;

import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.api.ResultCode;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * OpenFeign 默认降级调用处理器（JDK 动态代理实现，无需 CGLIB，基于 Jackson 3 {@link JsonMapper}）。
 * <p>当未显式指定 {@code fallback} / {@code fallbackFactory} 时，按目标方法返回类型安全降级：
 * <ul>
 * <li>{@link List}/{@link Collection} → 空列表；{@link Set} → 空集合；{@link Map} → 空 Map；{@link Optional} → {@link Optional#empty()}；</li>
 * <li>{@link R} → 若下游返回体已是 {@link R} JSON 格式则透传解析，否则返回带非空错误文案的 {@code R.fail(500, msg)}；</li>
 * <li>其他引用类型返回 {@code null}，基本类型返回对应零值（避免自动拆箱抛 NPE）。</li>
 * </ul>
 *
 * @param <T> Feign 客户端接口类型
 */
public class MugsunFeignFallback<T> implements InvocationHandler {

	private static final Logger log = LoggerFactory.getLogger(MugsunFeignFallback.class);
	private static final String CODE_FIELD = "code";

	private final Class<T> targetType;
	private final String targetName;
	private final Throwable cause;
	private final JsonMapper jsonMapper;

	/**
	 * 创建默认降级调用处理器。
	 *
	 * @param targetType Feign 客户端接口类型
	 * @param targetName 目标服务名
	 * @param cause      触发降级的原始异常
	 * @param jsonMapper Jackson 3 映射器；为 {@code null} 时使用默认实例
	 */
	public MugsunFeignFallback(Class<T> targetType, String targetName, Throwable cause, JsonMapper jsonMapper) {
		this.targetType = Objects.requireNonNull(targetType, "targetType");
		this.targetName = targetName == null ? "" : targetName;
		this.cause = cause;
		this.jsonMapper = jsonMapper == null ? JsonMapper.builder().build() : jsonMapper;
	}

	@Override
	public Object invoke(Object proxy, Method method, Object[] args) {
		if (method.getDeclaringClass() == Object.class) {
			return switch (method.getName()) {
				case "equals" -> args != null && args.length == 1 && proxy == args[0];
				case "hashCode" -> hashCode();
				case "toString" -> targetType.getSimpleName() + "$Fallback(" + targetName + ")";
				default -> null;
			};
		}

		String errorMessage = resolveErrorMessage(cause);
		log.error("MugsunFeignFallback [{}.{}] service=[{}] cause=[{}]",
			targetType.getName(), method.getName(), targetName, errorMessage);

		Class<?> returnType = method.getReturnType();
		if (returnType == void.class || returnType == Void.class) {
			return null;
		}
		if (returnType == List.class || returnType == Collection.class) {
			return Collections.emptyList();
		}
		if (returnType == Set.class) {
			return Collections.emptySet();
		}
		if (returnType == Map.class) {
			return Collections.emptyMap();
		}
		if (returnType == Optional.class) {
			return Optional.empty();
		}
		if (returnType == R.class) {
			return buildFallbackR(errorMessage);
		}
		if (returnType.isPrimitive()) {
			return defaultPrimitive(returnType);
		}
		return null;
	}

	private R<?> buildFallbackR(String errorMessage) {
		if (cause instanceof FeignException feignException) {
			byte[] content = feignException.responseBody()
				.map(buf -> {
					byte[] bytes = new byte[buf.remaining()];
					buf.duplicate().get(bytes);
					return bytes;
				})
				.orElse(null);
			if (content != null && content.length > 0) {
				try {
					JsonNode node = jsonMapper.readTree(content);
					if (node != null && node.isObject() && node.has(CODE_FIELD)) {
						return jsonMapper.treeToValue(node, R.class);
					}
					String bodyText = new String(content, StandardCharsets.UTF_8).trim();
					if (!bodyText.isEmpty()) {
						return R.fail(ResultCode.SERVER_ERROR, bodyText);
					}
				} catch (Exception ignored) {
					// 下游响应非 JSON，回落为统一错误提示
				}
			}
		}
		return R.fail(ResultCode.SERVER_ERROR, errorMessage);
	}

	private static String resolveErrorMessage(Throwable throwable) {
		if (throwable == null) {
			return ResultCode.SERVER_ERROR.getMsg();
		}
		String msg = throwable.getMessage();
		if (msg != null && !msg.isBlank()) {
			return msg;
		}
		return throwable.getClass().getSimpleName();
	}

	private static Object defaultPrimitive(Class<?> type) {
		if (type == boolean.class) {
			return Boolean.FALSE;
		}
		if (type == byte.class) {
			return (byte) 0;
		}
		if (type == short.class) {
			return (short) 0;
		}
		if (type == int.class) {
			return 0;
		}
		if (type == long.class) {
			return 0L;
		}
		if (type == float.class) {
			return 0.0f;
		}
		if (type == double.class) {
			return 0.0d;
		}
		if (type == char.class) {
			return '\0';
		}
		return null;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof MugsunFeignFallback<?> that)) {
			return false;
		}
		return targetType.equals(that.targetType) && targetName.equals(that.targetName);
	}

	@Override
	public int hashCode() {
		return Objects.hash(targetType, targetName);
	}
}
