package com.mugsun.core.cloud.sentinel;

import com.alibaba.cloud.sentinel.feign.SentinelContractHolder;
import com.mugsun.core.cloud.feign.MugsunFallbackFactory;
import feign.Contract;
import feign.Feign;
import feign.InvocationHandlerFactory;
import feign.Target;
import org.springframework.beans.BeansException;
import org.springframework.cloud.openfeign.FallbackFactory;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.FeignClientFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Sentinel + OpenFeign 构建器：适配 Spring Cloud Alibaba 2025.1 / OpenFeign 5.x，
 * 优先使用 {@code @FeignClient} 声明的显式 {@code fallback} / {@code fallbackFactory}，
 * 未声明时自动挂载 {@link MugsunFallbackFactory} 兜底（同时安全兼容无 {@code @FeignClient} 注解的编程式目标）。
 */
public final class MugsunFeignSentinel {

	private MugsunFeignSentinel() {
	}

	/**
	 * 使用默认 {@link JsonMapper} 创建 Sentinel Feign 构建器。
	 *
	 * @return {@link Builder} 实例
	 */
	public static Builder builder() {
		return new Builder(null);
	}

	/**
	 * 使用指定 {@link JsonMapper} 创建 Sentinel Feign 构建器。
	 *
	 * @param jsonMapper Jackson 3 映射器；为 {@code null} 时使用默认实例
	 * @return {@link Builder} 实例
	 */
	public static Builder builder(JsonMapper jsonMapper) {
		return new Builder(jsonMapper);
	}

	/**
	 * 集成 Sentinel 资源埋点与 {@link MugsunFallbackFactory} 默认降级的 {@link Feign.Builder} 实现。
	 */
	public static final class Builder extends Feign.Builder implements ApplicationContextAware {

		private Contract contract = new Contract.Default();
		private final JsonMapper jsonMapper;
		private FeignClientFactory feignClientFactory;

		private Builder(JsonMapper jsonMapper) {
			this.jsonMapper = jsonMapper;
		}

		@Override
		public Feign.Builder invocationHandlerFactory(InvocationHandlerFactory invocationHandlerFactory) {
			throw new UnsupportedOperationException("MugsunFeignSentinel manages InvocationHandlerFactory internally");
		}

		@Override
		public Builder contract(Contract contract) {
			this.contract = contract;
			return this;
		}

		@Override
		@SuppressWarnings({"rawtypes", "unchecked"})
		public Feign internalBuild() {
			super.invocationHandlerFactory(new InvocationHandlerFactory() {
				@Override
				public InvocationHandler create(Target target, Map<Method, MethodHandler> dispatch) {
					FeignClient feignClient = AnnotationUtils.findAnnotation(target.type(), FeignClient.class);
					if (feignClient != null && feignClientFactory != null) {
						Class<?> fallback = feignClient.fallback();
						Class<?> fallbackFactory = feignClient.fallbackFactory();
						String contextId = StringUtils.hasText(feignClient.contextId())
							? feignClient.contextId()
							: (StringUtils.hasText(feignClient.name()) ? feignClient.name() : feignClient.value());

						if (void.class != fallback) {
							Object fallbackInstance = getFromContext(contextId, "fallback", fallback, target.type());
							return new MugsunSentinelInvocationHandler(target, dispatch,
								new FallbackFactory.Default(fallbackInstance));
						}
						if (void.class != fallbackFactory) {
							FallbackFactory<?> factoryInstance = (FallbackFactory<?>) getFromContext(
								contextId, "fallbackFactory", fallbackFactory, FallbackFactory.class);
							return new MugsunSentinelInvocationHandler(target, dispatch, factoryInstance);
						}
					}
					return new MugsunSentinelInvocationHandler(target, dispatch,
						new MugsunFallbackFactory(target, jsonMapper));
				}

				private Object getFromContext(String name, String type, Class<?> fallbackType, Class<?> targetType) {
					Object instance = feignClientFactory.getInstance(name, fallbackType);
					if (instance == null) {
						throw new IllegalStateException(String.format(
							"No %s instance of type %s found for feign client %s", type, fallbackType, name));
					}
					if (!targetType.isAssignableFrom(fallbackType)) {
						throw new IllegalStateException(String.format(
							"Incompatible %s instance: %s is not assignable to %s for feign client %s",
							type, fallbackType, targetType, name));
					}
					return instance;
				}
			});
			super.contract(new SentinelContractHolder(contract));
			return super.internalBuild();
		}

		@Override
		public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
			this.feignClientFactory = applicationContext.getBeanProvider(FeignClientFactory.class).getIfAvailable();
		}
	}
}
