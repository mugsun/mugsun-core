package com.mugsun.core.observability.web;

import com.mugsun.core.i18n.locale.LocaleNegotiator;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.i18n.message.MessageTranslator;
import com.mugsun.core.i18n.source.MessageBundles;
import com.mugsun.core.i18n.source.MugsunMessageSource;
import com.mugsun.core.observability.ActuatorAccessDecision;
import com.mugsun.core.observability.ObservabilityProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 门控过滤器：归一后路径判断 + 三种鉴权结论。机制与原单体一致（health/info 公开、其余 fail-closed），
 * 鉴权改走 SPI 后用桩实现断言，不再依赖任何具体安全框架的静态状态。
 */
class ActuatorAuthFilterTest {

	/** 按应用启动后的样子装上的翻译器（读类路径上所有翻译文件），没有它 I18n 只会原样返回中文 */
	private MessageTranslator translator;

	@BeforeEach
	void installTranslations() {
		MessageBundles bundles = MessageBundles.load(new PathMatchingResourcePatternResolver(), null);
		translator = new MessageTranslator(new MugsunMessageSource(bundles),
				new LocaleNegotiator(Locale.SIMPLIFIED_CHINESE, bundles.locales()));
		I18n.install(translator);
		LocaleContextHolder.resetLocaleContext();
	}

	@AfterEach
	void removeTranslations() {
		LocaleContextHolder.resetLocaleContext();
		I18n.uninstall(translator);
	}

	private static ActuatorAuthFilter filterWith(ActuatorAccessDecision decision) {
		return new ActuatorAuthFilter(new ObservabilityProperties(), (request, permission) -> decision);
	}

	private static MockHttpServletRequest request(String uri, String servletPath) {
		MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
		if (servletPath != null) {
			req.setServletPath(servletPath);
		}
		return req;
	}

	private static MockHttpServletResponse run(ActuatorAuthFilter filter, MockHttpServletRequest req,
			MockFilterChain chain) throws Exception {
		MockHttpServletResponse resp = new MockHttpServletResponse();
		filter.doFilter(req, resp, chain);
		return resp;
	}

	@Test
	@DisplayName("受保护端点未登录 → 401 且带统一响应码，不进后续链")
	void guardedRequiresLogin() throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.UNAUTHENTICATED),
				request("/actuator/metrics", "/actuator/metrics"), chain);
		assertThat(resp.getStatus()).isEqualTo(401);
		assertThat(resp.getContentAsString()).contains("\"code\":401");
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	@DisplayName("受保护端点已登录无权限 → 403，不进后续链")
	void guardedForbidden() throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.FORBIDDEN),
				request("/actuator/prometheus", "/actuator/prometheus"), chain);
		assertThat(resp.getStatus()).isEqualTo(403);
		assertThat(resp.getContentAsString()).contains("\"code\":403");
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	@DisplayName("未登录的 401 文案跟着请求语言走：英文请求回 Unauthorized，中文/没带语言回中文")
	void rejectionMessageFollowsAcceptLanguage() throws Exception {
		ActuatorAuthFilter filter = filterWith(ActuatorAccessDecision.UNAUTHENTICATED);

		MockHttpServletRequest english = request("/actuator/metrics", "/actuator/metrics");
		english.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9");
		MockHttpServletResponse englishResp = run(filter, english, new MockFilterChain());
		assertThat(englishResp.getStatus()).isEqualTo(401);
		assertThat(englishResp.getContentAsString()).contains("\"msg\":\"Unauthorized\"");

		MockHttpServletRequest chinese = request("/actuator/metrics", "/actuator/metrics");
		chinese.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9,en;q=0.8");
		MockHttpServletResponse chineseResp = run(filter, chinese, new MockFilterChain());
		assertThat(chineseResp.getStatus()).isEqualTo(401);
		assertThat(chineseResp.getContentAsString()).contains("\"msg\":\"请求未授权\"");

		MockHttpServletResponse noHeaderResp = run(filter,
				request("/actuator/metrics", "/actuator/metrics"), new MockFilterChain());
		assertThat(noHeaderResp.getContentAsString()).contains("\"msg\":\"请求未授权\"");
	}

	@Test
	@DisplayName("已登录无权限的 403 文案同样跟着请求语言走")
	void forbiddenMessageFollowsAcceptLanguage() throws Exception {
		ActuatorAuthFilter filter = filterWith(ActuatorAccessDecision.FORBIDDEN);

		MockHttpServletRequest english = request("/actuator/prometheus", "/actuator/prometheus");
		english.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9");
		MockHttpServletResponse englishResp = run(filter, english, new MockFilterChain());
		assertThat(englishResp.getStatus()).isEqualTo(403);
		assertThat(englishResp.getContentAsString()).contains("\"msg\":\"Access denied\"");

		MockHttpServletResponse noHeaderResp = run(filter,
				request("/actuator/prometheus", "/actuator/prometheus"), new MockFilterChain());
		assertThat(noHeaderResp.getStatus()).isEqualTo(403);
		assertThat(noHeaderResp.getContentAsString()).contains("\"msg\":\"没有访问权限\"");
	}

	@Test
	@DisplayName("已有当前语言时用当前语言，不看请求头（LocaleContext 优先于 Accept-Language）")
	void currentLocaleWinsOverHeader() throws Exception {
		ActuatorAuthFilter filter = filterWith(ActuatorAccessDecision.UNAUTHENTICATED);

		LocaleContextHolder.setLocale(Locale.ENGLISH);
		MockHttpServletResponse englishResp = run(filter,
				request("/actuator/metrics", "/actuator/metrics"), new MockFilterChain());
		assertThat(englishResp.getContentAsString()).contains("\"msg\":\"Unauthorized\"");

		LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
		MockHttpServletRequest englishHeader = request("/actuator/metrics", "/actuator/metrics");
		englishHeader.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9");
		MockHttpServletResponse chineseResp = run(filter, englishHeader, new MockFilterChain());
		assertThat(chineseResp.getContentAsString()).contains("\"msg\":\"请求未授权\"");
	}

	@Test
	@DisplayName("鉴权放行 → 进后续链（默认 200）")
	void allowedPasses() throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletRequest req = request("/actuator/metrics", "/actuator/metrics");
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.ALLOW), req, chain);
		assertThat(resp.getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isSameAs(req);
	}

	@Test
	@DisplayName("没有鉴权实现时 fail-closed：默认拒绝全部受保护端点")
	void denyAllByDefault() throws Exception {
		ActuatorAuthFilter filter = new ActuatorAuthFilter(new ObservabilityProperties());
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(filter, request("/actuator/env", "/actuator/env"), chain);
		assertThat(resp.getStatus()).isEqualTo(403);
		assertThat(chain.getRequest()).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {"/actuator/health", "/actuator/info", "/actuator/health/liveness",
			"/actuator/health/", "/actuator/info/"})
	@DisplayName("health/info（及子路径）公开，未登录也放行")
	void publicEndpointsPassWithoutLogin(String path) throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletRequest req = request(path, path);
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.UNAUTHENTICATED), req, chain);
		assertThat(resp.getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isSameAs(req);
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource({
			"尾斜杠, /actuator/metrics/, /actuator/metrics/",
			"分号参数, /actuator/metrics;jsessionid=1, /actuator/metrics",
			"中段矩阵, /actuator;x=1/metrics, /actuator/metrics",
			"编码字母, /actuator/metr%69cs, /actuator/metrics",
			"双斜杠, //actuator/metrics, /actuator/metrics",
			"中段双斜杠, /actuator//metrics, /actuator/metrics",
			"点段, /./actuator/metrics, /actuator/metrics",
			"上级段, /foo/../actuator/metrics, /actuator/metrics"
	})
	@DisplayName("能映射到受保护端点的路径变体 → 未登录 401")
	void protectedVariantsRequireLogin(String name, String uri, String servletPath) throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.UNAUTHENTICATED),
				request(uri, servletPath), chain);
		assertThat(resp.getStatus()).as(name).isEqualTo(401);
		assertThat(chain.getRequest()).as(name).isNull();
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource({
			"健康编码, /actuator/hea%6cth, /actuator/health",
			"健康分号, /actuator/health;jsessionid=1, /actuator/health",
			"信息编码, /actuator/inf%6f, /actuator/info"
	})
	@DisplayName("公开端点的路径变体归一后仍公开")
	void publicVariantsStillOpen(String name, String uri, String servletPath) throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletRequest req = request(uri, servletPath);
		MockHttpServletResponse resp = run(filterWith(ActuatorAccessDecision.UNAUTHENTICATED), req, chain);
		assertThat(resp.getStatus()).as(name).isEqualTo(200);
		assertThat(chain.getRequest()).as(name).isSameAs(req);
	}

	@Test
	@DisplayName("自定义根路径与公开清单按配置生效")
	void customBaseAndPublicPaths() throws Exception {
		ObservabilityProperties properties = new ObservabilityProperties();
		properties.setActuatorBasePath("/manage");
		properties.setPublicPaths(java.util.List.of("/manage/ping"));
		ActuatorAuthFilter filter = new ActuatorAuthFilter(properties,
				(request, permission) -> ActuatorAccessDecision.UNAUTHENTICATED);

		MockFilterChain pingChain = new MockFilterChain();
		MockHttpServletResponse pingResp = run(filter, request("/manage/ping", "/manage/ping"), pingChain);
		assertThat(pingResp.getStatus()).isEqualTo(200);

		MockFilterChain healthChain = new MockFilterChain();
		// 自定义公开清单后 health 不再自动公开（显式配置优先）
		MockHttpServletResponse healthResp = run(filter, request("/manage/health", "/manage/health"), healthChain);
		assertThat(healthResp.getStatus()).isEqualTo(401);

		MockFilterChain oldChain = new MockFilterChain();
		MockHttpServletResponse oldResp = run(filter, request("/actuator/metrics", "/actuator/metrics"), oldChain);
		assertThat(oldResp.getStatus()).isEqualTo(200);
		assertThat(oldChain.getRequest()).isNotNull();
	}

	@Test
	@DisplayName("带 context-path 时按应用内路径判断")
	void contextPathHonoured() {
		ActuatorAuthFilter filter = filterWith(ActuatorAccessDecision.ALLOW);
		MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/actuator/metrics");
		req.setContextPath("/api");
		req.setServletPath("/actuator/metrics");
		assertThat(ActuatorAuthFilter.lookupPath(req)).isEqualTo("/actuator/metrics");
		assertThat(filter.isGuarded(req)).isTrue();

		MockHttpServletRequest health = new MockHttpServletRequest("GET", "/api/actuator/health");
		health.setContextPath("/api");
		health.setServletPath("/actuator/health");
		assertThat(filter.isGuarded(health)).isFalse();
	}

	@Test
	@DisplayName("非 actuator 路径与形似前缀不鉴权")
	void nonActuatorSkipped() {
		ActuatorAuthFilter filter = filterWith(ActuatorAccessDecision.ALLOW);
		ObservabilityProperties properties = new ObservabilityProperties();
		assertThat(ActuatorAuthFilter.isGuardedPath("/api/users", properties.normalizedBasePath(),
				properties.effectivePublicPaths())).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuatorx", properties.normalizedBasePath(),
				properties.effectivePublicPaths())).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuators", properties.normalizedBasePath(),
				properties.effectivePublicPaths())).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath("/", properties.normalizedBasePath(),
				properties.effectivePublicPaths())).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath(null, properties.normalizedBasePath(),
				properties.effectivePublicPaths())).isFalse();
		assertThat(filter.isGuarded(request("/api/users", "/api/users"))).isFalse();
	}

	@Test
	@DisplayName("段感知：根路径需鉴权；health/info 精确与子路径公开")
	void segmentAwareClassification() {
		ObservabilityProperties properties = new ObservabilityProperties();
		String base = properties.normalizedBasePath();
		java.util.List<String> pub = properties.effectivePublicPaths();
		assertThat(pub).containsExactly("/actuator/health", "/actuator/info");
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator", base, pub)).isTrue();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/", base, pub)).isTrue();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/metrics", base, pub)).isTrue();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/prometheus", base, pub)).isTrue();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/health", base, pub)).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/health/liveness", base, pub)).isFalse();
		assertThat(ActuatorAuthFilter.isGuardedPath("/actuator/info", base, pub)).isFalse();
	}
}
