package com.mugsun.core.observability.logging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 日志凭证脱敏规则测试：凭证必换为 ***，形似非凭证的文本一字不动。
 */
@DisplayName("日志凭证脱敏规则 LogSecrets 测试")
class LogSecretsTest {

	static final String TOKEN = String.join(".", "eyJ" + "hbGciOiJIUzI1NiJ9", "eyJ" + "zdWIiOiJtdWdzdW4ifQ",
		"c2lnbmF0dXJlLWZha2U_-x");

	static final String REQUEST_DUMP = "Send request fail, request = InstanceRequest{headers={accessToken=" + TOKEN
			+ ", app=unknown}, requestId='null'}, retryTimes = 0, errorMessage = Client not connected, current status:UNHEALTHY";

	@Test
	void nacosRequestDumpLosesOnlyTheToken() {
		assertThat(LogSecrets.mask(REQUEST_DUMP))
			.isEqualTo("Send request fail, request = InstanceRequest{headers={accessToken=***"
					+ ", app=unknown}, requestId='null'}, retryTimes = 0, errorMessage = Client not connected, current status:UNHEALTHY");
	}

	@Test
	void tokenLastAmongTheHeaders() {
		assertThat(LogSecrets.mask("ConfigBatchListenRequest{headers={charset=UTF-8, accessToken=" + TOKEN + "}, requestId='null'}"))
			.isEqualTo("ConfigBatchListenRequest{headers={charset=UTF-8, accessToken=***}, requestId='null'}");
	}

	@Test
	void accessTokenThatIsNotAJwt() {
		assertThat(LogSecrets.mask("headers={accessToken=0f3c9a.opaque-value, app=unknown}"))
			.isEqualTo("headers={accessToken=***, app=unknown}");
	}

	@ParameterizedTest
	@ValueSource(strings = {"{\"accessToken\":\"<T>\",\"tokenTtl\":18000}", "Authorization: Bearer <T>", "token [<T>] expired",
			"redirect=%2Fws%2Fmessage%3Ftoken%3D<T>", "<T>"})
	void jwtInAnyWriting(String template) {
		assertThat(LogSecrets.mask(template.replace("<T>", TOKEN))).isEqualTo(template.replace("<T>", "***"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"/ws/message?token=<T>", "ws://127.0.0.1:8080/ws/message?token=<T>&v=2",
			"GET \"/ws/message?tenant=1&token=<T>\" failed", "<a href='/ws/message?token=<T>'>"})
	void loginTokenInAnAddress(String template) {
		for (String token : List.of("9f8e7d6c-5b4a.opaque_login.token", TOKEN)) {
			assertThat(LogSecrets.mask(template.replace("<T>", token))).isEqualTo(template.replace("<T>", "***"));
		}
	}

	@Test
	void nacosClientInitProperties() {
		assertThat(LogSecrets.mask("Nacos client key init properties: \n\tserverAddr=nacos:8848\n\tusername=someone\n"
				+ "\tpassword=ab****************************yz\n"))
			.isEqualTo("Nacos client key init properties: \n\tserverAddr=nacos:8848\n\tusername=someone\n\tpassword=***\n");
	}

	@ParameterizedTest
	@ValueSource(strings = {"jdbc:postgresql://db:5432/mugsun?user=mugsun&password=<P>&ssl=true", "NACOS_PASSWORD=<P>",
			"oldPassword=<P> newPassword=<P>"})
	void passwords(String template) {
		assertThat(LogSecrets.mask(template.replace("<P>", "s3cr,et}(x"))).isEqualTo(template.replace("<P>", "***"));
	}

	@Test
	void tokenInsideAStackTrace() {
		String stack = "\n\tat com.example.Caller.call(Caller.java:12)\n\tat com.example.Main.main(Main.java:5)\n";
		assertThat(LogSecrets.mask("调用失败\njava.lang.IllegalStateException: " + REQUEST_DUMP + stack))
			.isEqualTo("调用失败\njava.lang.IllegalStateException: " + REQUEST_DUMP.replace(TOKEN, "***") + stack);
	}

	@Test
	void maskingTwiceChangesNothingMore() {
		String once = LogSecrets.mask(REQUEST_DUMP + " /ws/message?token=abc password=xyz " + TOKEN);
		assertThat(once).doesNotContain(TOKEN).doesNotContain("abc").doesNotContain("xyz");
		assertThat(LogSecrets.mask(once)).isEqualTo(once);
	}

	@Test
	void nothingToMask() {
		assertThat(LogSecrets.mask(null)).isNull();
		assertThat(LogSecrets.mask("")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"Started TrackApplication in 8.2 seconds",
			"at com.mugsun.finance.MoneyJournalService.MoneyJournalEntry.toString(MoneyJournalService.java:42)",
			"etag=eyJhbGciOiJIUzI1NiJ9", "eyJhbGciOiJIUzI1NiJ9.plain-second-part.third-part",
			"accessTokenTtl=18000, tokenTtl=18000", "passwordEncoder=bcrypt",
			"csrf token=abc rejected",
			"password= accessToken=, app=unknown /ws/message?token=&v=2"})
	void leavesLookalikesAlone(String text) {
		assertThat(LogSecrets.mask(text)).isEqualTo(text);
	}
}
