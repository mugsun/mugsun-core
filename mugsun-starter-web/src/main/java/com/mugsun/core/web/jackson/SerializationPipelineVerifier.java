package com.mugsun.core.web.jackson;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.json.JsonMapper;

/**
 * 启动期 Jackson 3 序列化管线校验器：核对 5 条传输链路的 {@code preferred-json-mapper}、
 * 容器中存在唯一主管线 {@link JsonMapper} Bean、容器内 0 个 Jackson 2 {@code ObjectMapper} Bean，
 * 以及 {@code SORT_PROPERTIES_ALPHABETICALLY=false} 和 {@code DEFAULT_VIEW_INCLUSION=true} 两项契约。
 * <p>任一项失守均立即抛出 {@link IllegalStateException} 中断启动；可通过 {@code mugsun.jackson.pipeline-check=false} 关闭。
 */
public class SerializationPipelineVerifier implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(SerializationPipelineVerifier.class);

	static final String JACKSON2_OBJECT_MAPPER = String.join(".", "com", "fasterxml", "jackson", "databind", "ObjectMapper");
	private static final String CHECK_SWITCH = "mugsun.jackson.pipeline-check";

	private final ApplicationContext applicationContext;
	private final String forbiddenMapperClassName;

	/**
	 * 创建启动期 Jackson 3 序列化管线校验器。
	 *
	 * @param applicationContext Spring 应用上下文
	 */
	public SerializationPipelineVerifier(ApplicationContext applicationContext) {
		this(applicationContext, JACKSON2_OBJECT_MAPPER);
	}

	SerializationPipelineVerifier(ApplicationContext applicationContext, String forbiddenMapperClassName) {
		this.applicationContext = applicationContext;
		this.forbiddenMapperClassName = forbiddenMapperClassName;
	}

	@Override
	public void afterSingletonsInstantiated() {
		for (String key : Jackson3PreferenceEnvironmentPostProcessor.PREFERRED_MAPPER_KEYS) {
			assertPreferredMapper(key);
		}
		JsonMapper jsonMapper = assertJackson3MapperPresent();
		assertNoJackson2MapperBean();
		assertContractFeatures(jsonMapper);
		log.info("Mugsun serialization pipeline verified: Jackson 3 JsonMapper active, 0 Jackson 2 ObjectMapper beans");
	}

	private void assertPreferredMapper(String key) {
		Environment environment = applicationContext.getEnvironment();
		String actual = environment.getProperty(key);
		if (actual == null || Jackson3PreferenceEnvironmentPostProcessor.EXPECTED_MAPPER.equals(actual)) {
			return;
		}
		throw new IllegalStateException(String.format(
			"序列化管线校验失败：属性 %s 实际取值为 %s，期望 %s。"
				+ "改回其他映射器会导致大整数转字符串、@MugsunView 视图过滤等 Jackson 3 约定静默失效。"
				+ "请移除对该属性的覆盖；确需关闭校验时可设置 %s=false。",
			key, actual, Jackson3PreferenceEnvironmentPostProcessor.EXPECTED_MAPPER, CHECK_SWITCH));
	}

	private JsonMapper assertJackson3MapperPresent() {
		JsonMapper jsonMapper = applicationContext.getBeanProvider(JsonMapper.class).getIfAvailable();
		if (jsonMapper == null) {
			throw new IllegalStateException(String.format(
				"序列化管线校验失败：容器中不存在 Jackson 3 的 JsonMapper Bean。"
					+ "请确认 spring-boot-starter-jackson 在依赖树中且 JacksonAutoConfiguration 未被排除；"
					+ "确需关闭校验时可设置 %s=false。",
				CHECK_SWITCH));
		}
		return jsonMapper;
	}

	private void assertNoJackson2MapperBean() {
		ClassLoader classLoader = applicationContext.getClassLoader();
		if (!ClassUtils.isPresent(forbiddenMapperClassName, classLoader)) {
			return;
		}
		Class<?> mapperType = ClassUtils.resolveClassName(forbiddenMapperClassName, classLoader);
		String[] beanNames = applicationContext.getBeanNamesForType(mapperType, true, false);
		if (beanNames.length == 0) {
			return;
		}
		throw new IllegalStateException(String.format(
			"序列化管线校验失败：容器中检测到 Jackson 2 ObjectMapper Bean [%s]。"
				+ "这通常由 spring-boot-jackson2 自动装配或手工注册引起，会与 Jackson 3 JsonMapper 形成双映射器冲突。"
				+ "请排除 spring-boot-jackson2 并移除 Jackson 2 Bean 定义；确需关闭校验时可设置 %s=false。",
			String.join(", ", beanNames), CHECK_SWITCH));
	}

	private void assertContractFeatures(JsonMapper jsonMapper) {
		SerializationConfig config = jsonMapper.serializationConfig();
		if (config.isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)) {
			throw new IllegalStateException(
				"序列化管线校验失败：SORT_PROPERTIES_ALPHABETICALLY 处于开启状态，响应字段将按字母序而非声明序输出。"
					+ "请检查是否有定制器或 spring.jackson.mapper.* 配置覆盖了 Jackson3ContractCustomizer。");
		}
		if (!config.isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION)) {
			throw new IllegalStateException(
				"序列化管线校验失败：DEFAULT_VIEW_INCLUSION 处于关闭状态，@MugsunView 接口将丢失未标注视图的字段。"
					+ "请检查是否有定制器或 spring.jackson.use-jackson2-defaults 覆盖了 Jackson3ContractCustomizer。");
		}
	}
}
