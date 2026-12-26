package com.mugsun.core.cloud.sentinel;

import com.alibaba.cloud.sentinel.feign.SentinelContractHolder;
import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.context.ContextUtil;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import feign.Feign;
import feign.InvocationHandlerFactory;
import feign.MethodMetadata;
import feign.Target;
import org.springframework.cloud.openfeign.FallbackFactory;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Sentinel + OpenFeign 调用处理器：为每次 Feign 出站调用创建 Sentinel {@link EntryType#OUT} 资源埋点，
 * 发生限流/熔断或业务异常时记录 {@link Tracer#trace(Throwable)} 并委托 {@link FallbackFactory} 降级。
 */
public class MugsunSentinelInvocationHandler implements InvocationHandler {

	private final Target<?> target;
	private final Map<Method, InvocationHandlerFactory.MethodHandler> dispatch;
	private final FallbackFactory<?> fallbackFactory;
	private final Map<Method, Method> fallbackMethodMap;

	/**
	 * 创建带降级工厂的 Sentinel Feign 调用处理器。
	 *
	 * @param target          OpenFeign 目标定义
	 * @param dispatch        方法到 {@link InvocationHandlerFactory.MethodHandler} 的分派表
	 * @param fallbackFactory 降级工厂，可为 {@code null}
	 */
	public MugsunSentinelInvocationHandler(Target<?> target,
			Map<Method, InvocationHandlerFactory.MethodHandler> dispatch,
			FallbackFactory<?> fallbackFactory) {
		this.target = Objects.requireNonNull(target, "target");
		this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
		this.fallbackFactory = fallbackFactory;
		this.fallbackMethodMap = toFallbackMethod(dispatch);
	}

	/**
	 * 创建不带降级工厂的 Sentinel Feign 调用处理器。
	 *
	 * @param target   OpenFeign 目标定义
	 * @param dispatch 方法到 {@link InvocationHandlerFactory.MethodHandler} 的分派表
	 */
	public MugsunSentinelInvocationHandler(Target<?> target,
			Map<Method, InvocationHandlerFactory.MethodHandler> dispatch) {
		this(target, dispatch, null);
	}

	@Override
	public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
		if ("equals".equals(method.getName()) && method.getParameterCount() == 1) {
			try {
				Object otherHandler = args != null && args.length > 0 && args[0] != null
					? Proxy.getInvocationHandler(args[0]) : null;
				return equals(otherHandler);
			} catch (IllegalArgumentException e) {
				return false;
			}
		} else if ("hashCode".equals(method.getName()) && method.getParameterCount() == 0) {
			return hashCode();
		} else if ("toString".equals(method.getName()) && method.getParameterCount() == 0) {
			return toString();
		}

		InvocationHandlerFactory.MethodHandler methodHandler = this.dispatch.get(method);
		if (!(target instanceof Target.HardCodedTarget<?> hardCodedTarget)) {
			return methodHandler.invoke(args);
		}

		MethodMetadata methodMetadata = SentinelContractHolder.METADATA_MAP
			.get(hardCodedTarget.type().getName() + Feign.configKey(hardCodedTarget.type(), method));
		if (methodMetadata == null) {
			return methodHandler.invoke(args);
		}

		String resourceName = methodMetadata.template().method().toUpperCase()
			+ ":" + hardCodedTarget.url() + methodMetadata.template().path();
		Entry entry = null;
		try {
			ContextUtil.enter(resourceName);
			entry = SphU.entry(resourceName, EntryType.OUT, 1, args);
			return methodHandler.invoke(args);
		} catch (Throwable ex) {
			if (!BlockException.isBlockException(ex)) {
				Tracer.trace(ex);
			}
			if (fallbackFactory != null) {
				try {
					Object fallback = fallbackFactory.create(ex);
					return fallbackMethodMap.get(method).invoke(fallback, args);
				} catch (IllegalAccessException e) {
					throw new AssertionError(e);
				} catch (InvocationTargetException e) {
					throw e.getCause() != null ? e.getCause() : e;
				}
			}
			throw ex;
		} finally {
			if (entry != null) {
				entry.exit(1, args);
			}
			ContextUtil.exit();
		}
	}

	@Override
	public boolean equals(Object obj) {
		if (obj instanceof MugsunSentinelInvocationHandler other) {
			return target.equals(other.target);
		}
		return false;
	}

	@Override
	public int hashCode() {
		return target.hashCode();
	}

	@Override
	public String toString() {
		return target.toString();
	}

	static Map<Method, Method> toFallbackMethod(Map<Method, InvocationHandlerFactory.MethodHandler> dispatch) {
		Map<Method, Method> result = new LinkedHashMap<>();
		for (Method method : dispatch.keySet()) {
			method.trySetAccessible();
			result.put(method, method);
		}
		return result;
	}
}
