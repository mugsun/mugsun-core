package com.mugsun.core.web.jackson;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.core.Ordered;
import tools.jackson.databind.AnnotationIntrospector;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.introspect.AnnotationIntrospectorPair;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.json.JsonMapper;

/**
 * Jackson 3 报文契约定制器：以最低优先级（{@link Ordered#LOWEST_PRECEDENCE}）执行，
 * 确保 Spring Boot 4 默认定制器之后仍锁定两项 Jackson 3 反转的报文契约并接入 {@link MugsunView} 内省器：
 * <ul>
 * <li>{@code SORT_PROPERTIES_ALPHABETICALLY = false}：保持字段声明顺序，防止响应字节变化破坏签名与幂等校验；</li>
 * <li>{@code DEFAULT_VIEW_INCLUSION = true}：未标注 {@link MugsunView}/{@code @JsonView} 的字段默认输出，不因视图过滤丢失。</li>
 * </ul>
 */
public class Jackson3ContractCustomizer implements JsonMapperBuilderCustomizer, Ordered {

	@Override
	public void customize(JsonMapper.Builder builder) {
		builder.disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);
		builder.enable(MapperFeature.DEFAULT_VIEW_INCLUSION);

		MugsunViewAnnotationIntrospector viewIntrospector = new MugsunViewAnnotationIntrospector();
		AnnotationIntrospector existing = builder.annotationIntrospector();
		if (existing == null || existing.getClass() == JacksonAnnotationIntrospector.class) {
			builder.annotationIntrospector(viewIntrospector);
		} else if (!(existing instanceof MugsunViewAnnotationIntrospector)) {
			builder.annotationIntrospector(AnnotationIntrospectorPair.create(viewIntrospector, existing));
		}
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE;
	}
}
