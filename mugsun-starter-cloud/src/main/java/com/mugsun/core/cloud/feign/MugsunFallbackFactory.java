package com.mugsun.core.cloud.feign;

import feign.Target;
import org.springframework.cloud.openfeign.FallbackFactory;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.util.Objects;

/**
 * Mugsun OpenFeign 默认降级工厂：基于标准 JDK {@link Proxy} 为 {@code @FeignClient} 接口生成零样板降级代理，
 * 避免为每个远程接口手写重复的 fallback 类，同时兼容显式类型化 {@link FallbackFactory} 覆盖。
 *
 * @param <T> Feign 客户端接口类型
 */
public class MugsunFallbackFactory<T> implements FallbackFactory<T> {

	private final Target<T> target;
	private final JsonMapper jsonMapper;

	/**
	 * 使用默认 Jackson 3 {@link JsonMapper} 创建降级工厂。
	 *
	 * @param target OpenFeign 目标定义
	 */
	public MugsunFallbackFactory(Target<T> target) {
		this(target, JsonMapper.builder().build());
	}

	/**
	 * 使用指定 {@link JsonMapper} 创建降级工厂。
	 *
	 * @param target     OpenFeign 目标定义
	 * @param jsonMapper Jackson 3 映射器；为 {@code null} 时使用默认实例
	 */
	public MugsunFallbackFactory(Target<T> target, JsonMapper jsonMapper) {
		this.target = Objects.requireNonNull(target, "target");
		this.jsonMapper = jsonMapper == null ? JsonMapper.builder().build() : jsonMapper;
	}

	@Override
	@SuppressWarnings("unchecked")
	public T create(Throwable cause) {
		Class<T> targetType = target.type();
		if (!targetType.isInterface()) {
			throw new IllegalArgumentException(
				"MugsunFallbackFactory 仅支持接口类型 Feign 客户端，实际类型：" + targetType.getName());
		}
		return (T) Proxy.newProxyInstance(
			targetType.getClassLoader(),
			new Class<?>[]{targetType},
			new MugsunFeignFallback<>(targetType, target.name(), cause, jsonMapper));
	}
}
