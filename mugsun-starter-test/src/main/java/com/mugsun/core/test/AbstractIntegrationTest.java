package com.mugsun.core.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 集成测试基座：Testcontainers 单例容器（PostgreSQL/Redis，JVM 级复用）+ 动态配置覆写 + 真实端口 HTTP 辅助。
 *
 * <p>泛化自 mugsun-boot 的 {@code com.mugsun.boot.AbstractIntegrationTest}（boot 现行实现，B1 线改版后）：
 * 保留 {@code @ActiveProfiles("test")}、随机端口 {@code @SpringBootTest}、{@code @AutoConfigureTestRestTemplate}
 * （SB4 起 TestRestTemplate 不再自动提供，须显式打开）、容器动态属性注册、{@code PROPERTY_OVERRIDES} 覆写表、
 * {@code readBody}/{@code authHeaders}/{@code get}/{@code post}/{@code postText} 与附加库辅助。
 *
 * <p><b>刻意不搬的 boot 特化部分</b>（留在 boot 基座，抽取时勿回流）：SM2 登录链路与 {@code /auth/*} 端点、
 * {@code sys_user.must_change_password} 清理、SM4 测试密钥静态重置、埋点 track 数据源条件注册、
 * 以及 captcha/sms/springdoc/register/powerjob/文件存储等产品属性覆写。本基座只做装配与容器，
 * 登录桩、种子数据由各产品仓子类按自己的契约实现。
 *
 * <p>MockMvc 为可选注入：基座不强制 {@code @AutoConfigureMockMvc}（那会改变上下文缓存键），
 * 需要 MockMvc 的子类自行标注该注解，{@link #mockMvc} 字段非空即为已装配。
 */
@ActiveProfiles("test")
// Spring Boot 4 起 TestRestTemplate 不再随 @SpringBootTest 自动提供，要显式打开
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractIntegrationTest {

	/** Sa-Token 令牌请求头（裸 token，无前缀；与 boot 基座约定一致） */
	protected static final String TOKEN_HEADER = "Authorization";

	/**
	 * 子类在静态初始化块里放入的覆盖项，在容器属性末尾注册、优先于容器默认值
	 * （父子各写一个 {@code @DynamicPropertySource} 时父类后执行，子类无法覆盖同名属性）。
	 * 只给独立 surefire fork 里的测试用，否则会污染同 JVM 后续上下文。
	 */
	protected static final Map<String, Supplier<Object>> PROPERTY_OVERRIDES = new LinkedHashMap<>();

	@DynamicPropertySource
	static void containerProperties(DynamicPropertyRegistry registry) {
		MugsunTestContainers.registerProperties(registry);
		MugsunTestContainers.registerOverrides(registry, PROPERTY_OVERRIDES);
	}

	@LocalServerPort
	protected int port;

	@Autowired
	protected TestRestTemplate rest;

	/** 无数据源的模块测试可为 null（纯 Web 契约用例）；需要直查库的用例由应用装配提供 */
	@Autowired(required = false)
	protected JdbcTemplate jdbc;

	/** 子类加 {@code @AutoConfigureMockMvc} 后非空；默认真实端口调用走 {@link #rest} */
	@Autowired(required = false)
	protected MockMvc mockMvc;

	@BeforeAll
	static void containersRunning() {
		MugsunTestContainers.ensureStarted();
		assertThat(MugsunTestContainers.containersRunning())
				.as("PostgreSQL/Redis 容器已启动").isTrue();
	}

	protected final ObjectMapper om = new ObjectMapper();

	/** 解析响应信封为 JsonNode（非 JSON 响应直接抛错，避免静默空断言） */
	protected JsonNode readBody(ResponseEntity<String> response) {
		try {
			return om.readTree(response.getBody());
		} catch (Exception e) {
			throw new IllegalStateException("响应体非 JSON：" + response.getBody(), e);
		}
	}

	/** 带 token 的请求头（裸 token，与前端一致） */
	protected HttpHeaders authHeaders(String token) {
		return authHeaders(token, TOKEN_HEADER);
	}

	/** 带 token 的请求头（自定义头名；token 为 null 时只设 Content-Type） */
	protected HttpHeaders authHeaders(String token, String headerName) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		if (token != null) {
			headers.set(headerName, token);
		}
		return headers;
	}

	protected ResponseEntity<String> get(String url, String token) {
		return rest.exchange(url, HttpMethod.GET, new HttpEntity<>(authHeaders(token)), String.class);
	}

	protected ResponseEntity<String> post(String url, Object body, String token) {
		return rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body, authHeaders(token)), String.class);
	}

	/** 原文 POST（text/plain）：KML/GPX 等原文直接作请求体提交，不包成 JSON */
	protected ResponseEntity<String> postText(String url, String body, String token) {
		HttpHeaders headers = authHeaders(token);
		headers.setContentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8));
		return rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
	}

	/**
	 * 带任意附加请求头的 GET（泛化自 boot 基座的 {@code getWithTenantHeader}：
	 * 租户头 {@code X-Tenant-Id} 等产品头名由调用方传入，本基座不感知产品语义）。
	 */
	protected ResponseEntity<String> getWithHeader(String url, String token, String headerName, String headerValue) {
		HttpHeaders headers = authHeaders(token);
		headers.set(headerName, headerValue);
		return rest.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
	}

	/** Testcontainers 主库 JDBC（租户独立源等联调用） */
	protected static String primaryJdbcUrl() {
		return MugsunTestContainers.primaryJdbcUrl();
	}

	protected static String primaryJdbcUsername() {
		return MugsunTestContainers.primaryJdbcUsername();
	}

	protected static String primaryJdbcPassword() {
		return MugsunTestContainers.primaryJdbcPassword();
	}

	/**
	 * 在同容器创建附加库（idempotent）。用于租户独立数据源联调，不污染主库 schema。
	 */
	protected static void ensureExtraDatabase(String databaseName) {
		MugsunTestContainers.ensureExtraDatabase(databaseName);
	}

	/** 将主库 JDBC URL 的库名段替换为指定库 */
	protected static String jdbcUrlForDatabase(String databaseName) {
		return MugsunTestContainers.jdbcUrlForDatabase(databaseName);
	}
}
