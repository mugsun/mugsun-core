package com.mugsun.core.xss;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.mugsun.core.xss.annotation.XssIgnore;
import com.mugsun.core.xss.config.MugsunXssAutoConfiguration;
import com.mugsun.core.xss.config.XssProperties;
import com.mugsun.core.xss.core.XssMode;
import com.mugsun.core.xss.core.XssRequestContext;
import com.mugsun.core.xss.core.XssSanitizer;
import com.mugsun.core.xss.web.XssFilter;
import com.mugsun.core.xss.web.XssStringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("XSS 防护 starter 测试")
class MugsunXssTest {

	record ArticlePayload(String title, @XssIgnore String rawHtml) {
	}

	@Test
	@DisplayName("默认关闭；配置 mugsun.xss.enabled=true 后装配全部 Bean")
	void disabledByDefaultAndEnabledOnProperty() {
		WebApplicationContextRunner runner = new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(MugsunXssAutoConfiguration.class));

		runner.run(ctx -> assertThat(ctx).doesNotHaveBean(XssSanitizer.class));

		runner.withPropertyValues("mugsun.xss.enabled=true", "mugsun.xss.mode=RELAXED")
			.run(ctx -> {
				assertThat(ctx).hasSingleBean(XssSanitizer.class);
				assertThat(ctx.getBean(XssSanitizer.class).mode()).isEqualTo(XssMode.RELAXED);
			});
	}

	@Test
	@DisplayName("三种净化模式：STRICT 剥离脚本保留中文、RELAXED 保留安全标签、ESCAPE 转义实体")
	void sanitizerModes() {
		XssSanitizer strict = new XssSanitizer(XssMode.STRICT);
		assertThat(strict.clean("<script>alert(1)</script>你好")).isEqualTo("你好");
		assertThat(strict.clean("<img src=x onerror=alert(1)>标题")).isEqualTo("标题");
		assertThat(strict.clean("普通中文 & 引号 \"OK\"")).isEqualTo("普通中文 & 引号 \"OK\"");

		XssSanitizer relaxed = new XssSanitizer(XssMode.RELAXED);
		assertThat(relaxed.clean("<p>正文</p><script>evil()</script>")).isEqualTo("<p>正文</p>");

		XssSanitizer escape = new XssSanitizer(XssMode.ESCAPE);
		assertThat(escape.clean("<b>a</b>")).isEqualTo("&lt;b&gt;a&lt;/b&gt;");
	}

	@Test
	@DisplayName("过滤器净化查询参数、跳过排除路径，JSON 反序列化仅在入站激活时净化并尊重 @XssIgnore")
	void filterAndScopedJsonDeserializer() throws Exception {
		XssProperties props = new XssProperties();
		props.setEnabled(true);
		props.setExcludePatterns(List.of("/inner/**"));
		XssSanitizer sanitizer = new XssSanitizer(XssMode.STRICT);
		XssFilter filter = new XssFilter(props, sanitizer, List.of());

		ObjectMapper mapper = new ObjectMapper();
		SimpleModule module = new SimpleModule();
		module.addDeserializer(String.class, new XssStringDeserializer(sanitizer));
		mapper.registerModule(module);

		String json = "{\"title\":\"<script>x</script>标题\",\"rawHtml\":\"<b>保留</b>\"}";

		// 1. 非 HTTP 请求上下文（模拟内部 RPC / 缓存反序列化）：原样不净化
		ArticlePayload outside = mapper.readValue(json, ArticlePayload.class);
		assertThat(outside.title()).isEqualTo("<script>x</script>标题");

		// 2. 普通 HTTP 入站请求：净化参数与未豁免字段，保留 @XssIgnore 字段
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/articles");
		req.setParameter("q", "<script>alert(1)</script>搜索");
		AtomicReference<String> seenParam = new AtomicReference<>();
		AtomicReference<ArticlePayload> seenBody = new AtomicReference<>();
		filter.doFilter(req, new MockHttpServletResponse(), (r, resp) -> {
			seenParam.set(r.getParameter("q"));
			try {
				seenBody.set(mapper.readValue(json, ArticlePayload.class));
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		assertThat(seenParam.get()).isEqualTo("搜索");
		assertThat(seenBody.get().title()).isEqualTo("标题");
		assertThat(seenBody.get().rawHtml()).isEqualTo("<b>保留</b>");
		assertThat(XssRequestContext.isActive()).isFalse();

		// 3. 排除路径 /inner/** 不净化
		MockHttpServletRequest innerReq = new MockHttpServletRequest("POST", "/inner/system/echo");
		innerReq.setParameter("q", "<script>raw</script>");
		AtomicReference<String> innerParam = new AtomicReference<>();
		filter.doFilter(innerReq, new MockHttpServletResponse(), new MockFilterChain() {
			@Override
			public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
				innerParam.set(request.getParameter("q"));
			}
		});
		assertThat(innerParam.get()).isEqualTo("<script>raw</script>");
	}
}
