package com.mugsun.core.doc.config;

import com.mugsun.core.doc.DocProperties;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * 接口文档信息自动配置（薄装配）：引入本模块就有标题/版本/描述齐全的 {@link OpenAPI} Bean，
 * SpringDoc 据此生成 {@code /v3/api-docs}（供前端生成契约类型）。
 *
 * <ul>
 * <li>信息文案全走 {@code mugsun.doc} 配置，联系与许可证按需填写；未配置时使用 {@link DocProperties} 缺省值。</li>
 * <li>分组可选：{@code mugsun.doc.groups} 写了才按组注册 {@link GroupedOpenApi}；留空不注册，
 * 文档保持单一 {@code /v3/api-docs} 端点不变。已自己定义 {@code GroupedOpenApi} Bean 的应用不要再配 groups。</li>
 * <li>门控：{@code mugsun.doc.enabled=false} 关掉本模块的信息/分组 Bean 并由后处理器关掉 springdoc 本身；
 * 生产环境默认关文档（见 {@link DocProperties#isEnabledInProd()}）。</li>
 * </ul>
 * <p>网关聚合文档（按服务转发 {@code /v3/api-docs/<服务>}）由网关层负责。
 * 应用自己注册了 {@code OpenAPI} Bean 时本模块让位（{@code @ConditionalOnMissingBean}）。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.doc", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(DocProperties.class)
public class MugsunDocAutoConfiguration {

	/**
	 * 分组注册器须在 BeanDefinition 阶段就跑，故用静态 {@code @Bean} 方法（不能让它等配置类实例化），
	 * 并直接从 {@link Environment} 绑定配置，不提前创建 {@link DocProperties} Bean。
	 */
	@Bean
	public static BeanDefinitionRegistryPostProcessor mugsunGroupedOpenApiRegistrar(Environment environment) {
		DocProperties properties = Binder.get(environment)
				.bind("mugsun.doc", Bindable.of(DocProperties.class))
				.orElseGet(DocProperties::new);
		return new GroupedOpenApiRegistrar(properties);
	}

	@Bean
	@ConditionalOnMissingBean
	public OpenAPI mugsunOpenAPI(DocProperties properties) {
		Info info = new Info()
				.title(properties.getTitle())
				.version(properties.getVersion())
				.description(properties.getDescription());
		if (hasText(properties.getContactName()) || hasText(properties.getContactUrl())
				|| hasText(properties.getContactEmail())) {
			info.contact(new Contact()
					.name(blankToNull(properties.getContactName()))
					.url(blankToNull(properties.getContactUrl()))
					.email(blankToNull(properties.getContactEmail())));
		}
		if (hasText(properties.getLicenseName()) || hasText(properties.getLicenseUrl())) {
			info.license(new License()
					.name(blankToNull(properties.getLicenseName()))
					.url(blankToNull(properties.getLicenseUrl())));
		}
		return new OpenAPI().info(info);
	}

	private static boolean hasText(String value) {
		return value != null && !value.isBlank();
	}

	private static String blankToNull(String value) {
		return hasText(value) ? value.trim() : null;
	}

	/**
	 * 按配置把每个分组注册成 {@link GroupedOpenApi} Bean（组数运行时才知道，用 BeanDefinition 注册表逐组登记）。
	 * 留空时什么都不登记；组名空白的配置跳过，避免生成无法命名的文档端点。
	 */
	static class GroupedOpenApiRegistrar implements BeanDefinitionRegistryPostProcessor {

		private final DocProperties properties;

		GroupedOpenApiRegistrar(DocProperties properties) {
			this.properties = properties;
		}

		@Override
		public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
			List<DocProperties.Group> groups = properties.getGroups();
			if (groups == null || groups.isEmpty()) {
				return;
			}
			for (DocProperties.Group group : groups) {
				if (group == null || !hasText(group.getName())) {
					continue;
				}
				String beanName = "mugsunDocGroupedOpenApi_" + group.getName().trim();
				if (registry.containsBeanDefinition(beanName)) {
					continue;
				}
				RootBeanDefinition definition = new RootBeanDefinition(GroupedOpenApi.class, () -> buildGroup(group));
				registry.registerBeanDefinition(beanName, definition);
			}
		}

		@Override
		public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
			// 分组在注册表阶段已登记，工厂阶段无需处理
		}

		private GroupedOpenApi buildGroup(DocProperties.Group group) {
			GroupedOpenApi.Builder builder = GroupedOpenApi.builder().group(group.getName().trim());
			if (group.getPathsToMatch() != null && !group.getPathsToMatch().isEmpty()) {
				builder.pathsToMatch(group.getPathsToMatch().toArray(new String[0]));
			}
			if (group.getPackagesToScan() != null && !group.getPackagesToScan().isEmpty()) {
				builder.packagesToScan(group.getPackagesToScan().toArray(new String[0]));
			}
			return builder.build();
		}
	}
}
