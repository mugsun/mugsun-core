package com.mugsun.core.web.jackson;

import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;

/**
 * Jackson 3 注解内省器：识别字段上的 {@link MugsunView} 注解并等价为标准 {@code @JsonView}，
 * 同时保留标准 {@code @JsonView} 与所有内置 Jackson 注解行为。
 */
public class MugsunViewAnnotationIntrospector extends JacksonAnnotationIntrospector {

	@Override
	public Class<?>[] findViews(MapperConfig<?> config, Annotated a) {
		MugsunView mugsunView = _findAnnotation(a, MugsunView.class);
		if (mugsunView != null && mugsunView.value() != MugsunView.Auto.class) {
			return new Class<?>[]{mugsunView.value()};
		}
		return super.findViews(config, a);
	}
}
