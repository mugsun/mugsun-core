package com.mugsun.core.web.jackson;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Mugsun 响应视图控制注解：支持字段级可见性标注与控制器级静态/动态角色视图过滤。
 * <p>字段上标注具体视图（如 {@code @MugsunView(Views.Admin.class)}），由
 * {@link MugsunViewAnnotationIntrospector} 桥接至 Jackson 3 视图引擎（同时兼容标准 {@code @JsonView}）。
 * Controller 方法或类上标注时：
 * <ul>
 * <li>指定具体视图类（如 {@code @MugsunView(Views.Summary.class)}）：静态视图模式；</li>
 * <li>默认 {@link Auto}（即 {@code @MugsunView}）：动态角色模式，由 {@link MugsunRoleSupplier} 与
 * {@link MugsunViewResolver} 按当前用户角色自动选择最高权限视图。</li>
 * </ul>
 */
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface MugsunView {

	/**
	 * 目标视图类型；用在控制器方法/类上且保持 {@link Auto} 时启用基于当前用户角色的动态视图解析。
	 *
	 * @return 目标视图类型 Class
	 */
	Class<?> value() default Auto.class;

	/** 动态解析占位标记（仅用于 Controller 方法或类） */
	interface Auto {
	}
}
