package com.mugsun.core.test;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 基座 HTTP 辅助冒烟：匿名子类直调纯辅助方法，不起 Spring 上下文、不拉容器。
 */
class AbstractIntegrationTestSupportTest {

	private final AbstractIntegrationTest support = new AbstractIntegrationTest() {
	};

	@Test
	void authHeadersCarriesJsonAndBareToken() {
		HttpHeaders headers = support.authHeaders("tok-1");
		assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
		assertThat(headers.getFirst(AbstractIntegrationTest.TOKEN_HEADER)).isEqualTo("tok-1");
	}

	@Test
	void authHeadersOmitsNullToken() {
		HttpHeaders headers = support.authHeaders(null);
		assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
		assertThat(headers.getFirst(AbstractIntegrationTest.TOKEN_HEADER)).isNull();
	}

	@Test
	void authHeadersSupportsCustomHeaderName() {
		HttpHeaders headers = support.authHeaders("v", "X-Tenant-Id");
		assertThat(headers.getFirst("X-Tenant-Id")).isEqualTo("v");
		assertThat(headers.getFirst(AbstractIntegrationTest.TOKEN_HEADER)).isNull();
	}

	@Test
	void readBodyParsesEnvelope() throws Exception {
		ResponseEntity<String> resp = ResponseEntity.ok("{\"code\":200,\"data\":{\"token\":\"t\"}}");
		assertThat(support.readBody(resp).path("data").path("token").asString()).isEqualTo("t");
	}

	@Test
	void readBodyRejectsNonJson() {
		ResponseEntity<String> resp = ResponseEntity.ok("not-json");
		assertThatThrownBy(() -> support.readBody(resp))
				.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void propertyOverridesStartEmpty() {
		assertThat(AbstractIntegrationTest.PROPERTY_OVERRIDES).isEmpty();
	}
}
