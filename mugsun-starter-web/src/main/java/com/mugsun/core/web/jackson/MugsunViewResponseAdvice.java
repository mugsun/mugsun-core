package com.mugsun.core.web.jackson;

import com.fasterxml.jackson.annotation.JsonView;
import com.mugsun.core.tool.context.UserContext;
import com.mugsun.core.tool.context.UserContextHolder;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.Collection;
import java.util.Map;

/**
 * {@link MugsunView} 响应拦截器：通过 Spring Framework 7 / Jackson 3 原生
 * {@link #determineWriteHints} 下发 {@code JsonView} 写入提示（不再使用已废弃的 {@code MappingJacksonValue} 包装）。
 * <p>方法级注解优先于类级注解；动态模式优先从自定义 {@link MugsunRoleSupplier} 获取角色，
 * 未注册时自动回落读取 {@link UserContextHolder} 中的当前用户角色。
 */
@ControllerAdvice
public class MugsunViewResponseAdvice implements ResponseBodyAdvice<Object> {

	private final MugsunViewResolver viewResolver;
	private final MugsunRoleSupplier roleSupplier;

	/**
	 * 创建响应视图拦截器。
	 *
	 * @param viewResolver 视图解析器
	 * @param roleSupplier 可选角色提供者；为 {@code null} 时回落读取 {@link UserContextHolder}
	 */
	public MugsunViewResponseAdvice(MugsunViewResolver viewResolver, MugsunRoleSupplier roleSupplier) {
		this.viewResolver = viewResolver;
		this.roleSupplier = roleSupplier;
	}

	@Override
	public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
		return returnType.hasMethodAnnotation(MugsunView.class)
			|| returnType.getDeclaringClass().isAnnotationPresent(MugsunView.class);
	}

	@Override
	public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
			Class<? extends HttpMessageConverter<?>> selectedConverterType, ServerHttpRequest request,
			ServerHttpResponse response) {
		return body;
	}

	@Override
	public Map<String, Object> determineWriteHints(Object body, MethodParameter returnType,
			MediaType selectedContentType, Class<? extends HttpMessageConverter<?>> selectedConverterType) {
		MugsunView annotation = returnType.getMethodAnnotation(MugsunView.class);
		if (annotation == null) {
			annotation = returnType.getDeclaringClass().getAnnotation(MugsunView.class);
		}
		if (annotation == null) {
			return null;
		}
		return Map.of(JsonView.class.getName(), resolveViewClass(annotation));
	}

	private Class<?> resolveViewClass(MugsunView annotation) {
		if (annotation.value() != MugsunView.Auto.class) {
			return annotation.value();
		}
		Collection<String> roles = resolveRoles();
		if (roles != null && !roles.isEmpty()) {
			return viewResolver.resolveByRoles(roles);
		}
		return viewResolver.getDefaultView();
	}

	private Collection<String> resolveRoles() {
		if (roleSupplier != null) {
			return roleSupplier.getRoles();
		}
		return UserContextHolder.current().map(UserContext::roles).orElse(null);
	}
}
