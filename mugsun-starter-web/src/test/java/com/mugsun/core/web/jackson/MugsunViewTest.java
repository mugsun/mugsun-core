package com.mugsun.core.web.jackson;

import com.fasterxml.jackson.annotation.JsonView;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.context.UserContext;
import com.mugsun.core.tool.context.UserContextHolder;
import com.mugsun.core.web.config.MugsunWebAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 {@link MugsunView} 四级视图继承、未标注字段默认包含、静态方法/类覆盖、
 * 动态角色解析（{@link UserContextHolder} 与自定义 {@link MugsunRoleSupplier}）以及标准 {@code @JsonView} 兼容。
 */
@DisplayName("@MugsunView 响应视图过滤测试")
class MugsunViewTest {

	private static final String TEMP_HOME = "mugsun.home=" + System.getProperty("java.io.tmpdir")
		+ "/mugsun-test-home-" + ProcessHandle.current().pid();

	private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(
			DispatcherServletAutoConfiguration.class,
			WebMvcAutoConfiguration.class,
			HttpMessageConvertersAutoConfiguration.class,
			JacksonAutoConfiguration.class,
			MugsunWebAutoConfiguration.class))
		.withPropertyValues(TEMP_HOME)
		.withUserConfiguration(ViewDemoConfig.class);

	@AfterEach
	void clearUserContext() {
		UserContextHolder.clear();
	}

	/** 自定义审计视图层级，用于验证 MugsunViewCustomizer 扩展 */
	interface AuditView extends Views.Admin {
	}

	static class UserProfile {
		public Long id = 1_957_432_109_876_543_210L; // 未标注视图：始终输出（且走 SafeNumberModule）

		@MugsunView(Views.Summary.class)
		public String nickname = "Alice";

		@MugsunView(Views.Detail.class)
		public String phone = "13800138000";

		@MugsunView(Views.Admin.class)
		public String deptCode = "ENG-01";

		@MugsunView(Views.SuperAdmin.class)
		public String secretKey = "top-secret";

		@JsonView(Views.Detail.class)
		public String standardJsonViewField = "compat-ok";
	}

	@Configuration(proxyBeanMethods = false)
	static class ViewDemoConfig {
		@Bean
		ViewDemoController viewDemoController() {
			return new ViewDemoController();
		}

		@Bean
		ClassAnnotatedController classAnnotatedController() {
			return new ClassAnnotatedController();
		}
	}

	@RestController
	static class ViewDemoController {
		@GetMapping("/view/summary")
		@MugsunView(Views.Summary.class)
		R<UserProfile> summary() {
			return R.data(new UserProfile());
		}

		@GetMapping("/view/detail")
		@MugsunView(Views.Detail.class)
		R<UserProfile> detail() {
			return R.data(new UserProfile());
		}

		@GetMapping("/view/admin")
		@MugsunView(Views.Admin.class)
		R<UserProfile> admin() {
			return R.data(new UserProfile());
		}

		@GetMapping("/view/super")
		@MugsunView(Views.SuperAdmin.class)
		R<UserProfile> superAdmin() {
			return R.data(new UserProfile());
		}

		@GetMapping("/view/auto")
		@MugsunView
		R<UserProfile> autoByRole() {
			return R.data(new UserProfile());
		}
	}

	@RestController
	@MugsunView(Views.Admin.class)
	static class ClassAnnotatedController {
		@GetMapping("/view/class-default")
		R<UserProfile> classDefault() {
			return R.data(new UserProfile());
		}

		@GetMapping("/view/method-override")
		@MugsunView(Views.Summary.class)
		R<UserProfile> methodOverride() {
			return R.data(new UserProfile());
		}
	}

	private static String fetch(MockMvc mvc, String path) throws Exception {
		return mvc.perform(get(path))
			.andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
	}

	@Test
	@DisplayName("静态四级视图继承过滤：高阶包含低阶，未标注字段始终保留，标准 @JsonView 同步生效")
	void staticViewHierarchy() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();
			MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

			String summary = fetch(mvc, "/view/summary");
			assertThat(summary)
				.contains("\"id\":\"1957432109876543210\"")
				.contains("\"nickname\":\"Alice\"")
				.doesNotContain("phone", "deptCode", "secretKey", "standardJsonViewField");

			String detail = fetch(mvc, "/view/detail");
			assertThat(detail)
				.contains("\"nickname\":\"Alice\"", "\"phone\":\"13800138000\"", "\"standardJsonViewField\":\"compat-ok\"")
				.doesNotContain("deptCode", "secretKey");

			String admin = fetch(mvc, "/view/admin");
			assertThat(admin)
				.contains("\"nickname\":\"Alice\"", "\"phone\":\"13800138000\"", "\"deptCode\":\"ENG-01\"")
				.doesNotContain("secretKey");

			String superAdmin = fetch(mvc, "/view/super");
			assertThat(superAdmin)
				.contains("\"nickname\":\"Alice\"", "\"phone\":\"13800138000\"", "\"deptCode\":\"ENG-01\"", "\"secretKey\":\"top-secret\"");
		});
	}

	@Test
	@DisplayName("类级 @MugsunView 作为默认策略，方法级注解优先覆盖类级")
	void methodAnnotationOverridesClassAnnotation() {
		runner.run(context -> {
			MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

			assertThat(fetch(mvc, "/view/class-default"))
				.contains("\"deptCode\":\"ENG-01\"")
				.doesNotContain("secretKey");

			assertThat(fetch(mvc, "/view/method-override"))
				.contains("\"nickname\":\"Alice\"")
				.doesNotContain("phone", "deptCode", "secretKey");
		});
	}

	@Test
	@DisplayName("动态模式 @MugsunView 自动读取 UserContextHolder 角色并取最高权限，匿名降级为 Summary")
	void dynamicModeUsesUserContextHolder() {
		runner.withPropertyValues("mugsun.jackson.view.role-mapping.operator=detail")
			.run(context -> {
				MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

				// 匿名：降级至 Summary
				UserContextHolder.clear();
				assertThat(fetch(mvc, "/view/auto"))
					.contains("\"nickname\":\"Alice\"")
					.doesNotContain("phone", "deptCode", "secretKey");

				// 配置的角色 operator → detail
				UserContextHolder.run(new UserContext(1L, "op", "000000", null, Set.of("operator"), Set.of()), () -> {
					try {
						assertThat(fetch(mvc, "/view/auto"))
							.contains("\"phone\":\"13800138000\"")
							.doesNotContain("deptCode", "secretKey");
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				});

				// 多角色（operator + admin）：取最高权限 Admin
				UserContextHolder.run(new UserContext(2L, "adm", "000000", null, Set.of("operator", "admin"), Set.of()), () -> {
					try {
						assertThat(fetch(mvc, "/view/auto"))
							.contains("\"deptCode\":\"ENG-01\"")
							.doesNotContain("secretKey");
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				});

				// 超管角色 super_admin：输出 SuperAdmin 全部字段
				UserContextHolder.run(new UserContext(3L, "root", "000000", null, Set.of("super_admin"), Set.of()), () -> {
					try {
						assertThat(fetch(mvc, "/view/auto"))
							.contains("\"secretKey\":\"top-secret\"");
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				});
			});
	}

	@Test
	@DisplayName("自定义 MugsunRoleSupplier 与 MugsunViewCustomizer 扩展生效")
	void customRoleSupplierAndViewCustomizer() {
		runner.withPropertyValues("mugsun.jackson.view.role-mapping.auditor=audit")
			.withBean(MugsunViewCustomizer.class, () -> resolver -> resolver.registerView("audit", AuditView.class, 2))
			.withBean(MugsunRoleSupplier.class, () -> () -> List.of("auditor"))
			.run(context -> {
				MugsunViewResolver resolver = context.getBean(MugsunViewResolver.class);
				assertThat(resolver.resolve("audit")).isEqualTo(AuditView.class);
				assertThat(resolver.resolve("unknown-view")).isEqualTo(Views.Summary.class);
				assertThat(resolver.resolveByRole("guest, auditor")).isEqualTo(AuditView.class);

				MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
				assertThat(fetch(mvc, "/view/auto"))
					.contains("\"deptCode\":\"ENG-01\"")
					.doesNotContain("secretKey");
			});
	}
}
