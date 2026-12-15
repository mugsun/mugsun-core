package com.mugsun.core.doc.config;

import com.mugsun.core.doc.DocProperties;
import io.swagger.v3.oas.models.OpenAPI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文档自动配置：缺省信息与原单体一致、配置覆盖生效、分组按需注册、总开关关时不注册；
 * 应用自备 OpenAPI Bean 时让位（合入时删掉原单体配置类才应出现，迁移期两边并存也不重复）。
 */
class MugsunDocAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunDocAutoConfiguration.class));

	@Test
	@DisplayName("缺省信息：标题/版本/描述与原单体一致，且不注册任何分组（单一端点不变）")
	void defaultInfo() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(OpenAPI.class);
			OpenAPI openAPI = context.getBean(OpenAPI.class);
			assertThat(openAPI.getInfo().getTitle()).isEqualTo("Mugsun API");
			assertThat(openAPI.getInfo().getVersion()).isEqualTo("1.0");
			assertThat(openAPI.getInfo().getDescription()).isEqualTo("Mugsun 平台接口文档（供前端 openapi 类型生成）");
			assertThat(openAPI.getInfo().getContact()).isNull();
			assertThat(openAPI.getInfo().getLicense()).isNull();
			assertThat(context.getBeansOfType(GroupedOpenApi.class)).isEmpty();
		});
	}

	@Test
	@DisplayName("配置覆盖标题版本描述，并按项写联系与许可证")
	void customInfo() {
		runner.withPropertyValues(
				"mugsun.doc.title=Demo API",
				"mugsun.doc.version=2.3",
				"mugsun.doc.description=演示文档",
				"mugsun.doc.contact-name=张三",
				"mugsun.doc.contact-email=a@example.com",
				"mugsun.doc.license-name=MIT").run(context -> {
			OpenAPI openAPI = context.getBean(OpenAPI.class);
			assertThat(openAPI.getInfo().getTitle()).isEqualTo("Demo API");
			assertThat(openAPI.getInfo().getVersion()).isEqualTo("2.3");
			assertThat(openAPI.getInfo().getDescription()).isEqualTo("演示文档");
			assertThat(openAPI.getInfo().getContact().getName()).isEqualTo("张三");
			assertThat(openAPI.getInfo().getContact().getEmail()).isEqualTo("a@example.com");
			assertThat(openAPI.getInfo().getContact().getUrl()).isNull();
			assertThat(openAPI.getInfo().getLicense().getName()).isEqualTo("MIT");
		});
	}

	@Test
	@DisplayName("mugsun.doc.enabled=false 时不注册信息 Bean")
	void disabledByProperty() {
		runner.withPropertyValues("mugsun.doc.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(OpenAPI.class);
			assertThat(context).doesNotHaveBean(DocProperties.class);
		});
	}

	@Test
	@DisplayName("应用自备 OpenAPI Bean 时让位，不重复注册")
	void userOpenApiWins() {
		runner.withUserConfiguration(UserOpenApiConfiguration.class).run(context -> {
			assertThat(context).hasSingleBean(OpenAPI.class);
			assertThat(context.getBean(OpenAPI.class).getInfo().getTitle()).isEqualTo("用户自备");
		});
	}

	@Configuration(proxyBeanMethods = false)
	static class UserOpenApiConfiguration {

		@Bean
		OpenAPI userOpenAPI() {
			return new OpenAPI().info(new io.swagger.v3.oas.models.info.Info().title("用户自备").version("9"));
		}
	}

	@Test
	@DisplayName("配置分组后按组注册 GroupedOpenApi，路径与包范围透传")
	void groupsRegisteredWhenConfigured() {
		runner.withPropertyValues(
				"mugsun.doc.groups[0].name=system",
				"mugsun.doc.groups[0].paths-to-match=/system/**",
				"mugsun.doc.groups[0].packages-to-scan=com.example.system",
				"mugsun.doc.groups[1].name=public",
				"mugsun.doc.groups[1].paths-to-match=/public/**").run(context -> {
			var groups = context.getBeansOfType(GroupedOpenApi.class);
			assertThat(groups).hasSize(2);
			assertThat(groups.values()).extracting(GroupedOpenApi::getGroup)
					.containsExactlyInAnyOrder("system", "public");
			GroupedOpenApi system = groups.values().stream()
					.filter(g -> "system".equals(g.getGroup())).findFirst().orElseThrow();
			assertThat(system.getPathsToMatch()).containsExactly("/system/**");
			assertThat(system.getPackagesToScan()).containsExactly("com.example.system");
		});
	}
}
