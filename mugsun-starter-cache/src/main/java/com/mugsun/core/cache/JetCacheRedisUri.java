package com.mugsun.core.cache;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisURI;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 把 {@code spring.data.redis} 的 host/port/password/database 合成 JetCache lettuce 所需的 {@code uri}，并回解析核对。
 *
 * <p>为什么要有这个类：JetCache 2.7 的 {@code redis.lettuce} 只认整串 {@code uri}，没有分字段口令；
 * 口令若裸拼进 {@code redis://:口令@host}，含 {@code @ : / ? # %} } 等字符时 Lettuce 会把 host/db 解析错，
 * 表现为「连上了错库」或「莫名其妙连不上」，且日志里看不出真因。所以口令按 userinfo 规则百分号编码
 * （比 Lettuce 自带 {@code urlEncode} 更严：会编码 {@code /}），合成后经 {@link RedisURI#create(URI)}
 * 按与 JetCache 相同的路径回解析核对 host/port/database/password，不一致立刻失败、拒绝启动，禁止静默连错。
 */
public final class JetCacheRedisUri {

	private JetCacheRedisUri() {
	}

	/**
	 * 合成 {@code redis://[ :encodedPassword@]host:port/database}。
	 *
	 * @param host     非空（会 trim，两端空白一律拒绝是因为那通常是占位符没解析的信号）
	 * @param port     1–65535
	 * @param password 可空；{@code null} / {@code ""} / 仅空白字符一律视为无口令（不写 userinfo）
	 * @param database ≥0
	 * @throws IllegalArgumentException host 为空 / port 越界 / database 为负
	 * @throws IllegalStateException    合成结果回解析与入参不一致（异常信息不含口令明文）
	 */
	public static String build(String host, int port, String password, int database) {
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("Redis host 不能为空");
		}
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("Redis port 非法: " + port);
		}
		if (database < 0) {
			throw new IllegalArgumentException("Redis database 非法: " + database);
		}
		String h = host.trim();
		String pw = (password == null || password.isBlank()) ? "" : password;
		String uri = pw.isEmpty()
			? "redis://" + h + ":" + port + "/" + database
			: "redis://:" + encodeUserInfo(pw) + "@" + h + ":" + port + "/" + database;
		assertRoundTrip(uri, h, port, pw, database);
		return uri;
	}

	/**
	 * userinfo 百分号编码：UTF-8 编码，空格转 {@code %20}（不用 {@code +}，userinfo 里 {@code +} 不是空格），
	 * 并编码 {@code *}、放行 {@code ~}。其余 {@code @ : / ? # % & =} 等一律由 {@link URLEncoder} 编码。
	 */
	public static String encodeUserInfo(String raw) {
		Objects.requireNonNull(raw, "raw");
		return URLEncoder.encode(raw, StandardCharsets.UTF_8)
			.replace("+", "%20")
			.replace("*", "%2A")
			.replace("%7E", "~");
	}

	/**
	 * 与 JetCache 相同的路径回解析核对：{@code URI.create} → {@code RedisURI.create(URI)}，
	 * 逐项核对 host/port/database/password；任何不一致（含口令未编码把 host 切错）都以
	 * {@link IllegalStateException} 拒绝启动。失败信息刻意不带口令原文（口令可能就是特殊字符本身）。
	 */
	public static void assertRoundTrip(String uri, String host, int port, String password, int database) {
		RedisURI parsed;
		try {
			parsed = RedisURI.create(URI.create(uri));
		} catch (RuntimeException e) {
			throw new IllegalStateException(
				"jetcache Redis URI 无法解析（口令可能含未编码特殊字符），已拒绝启动", e);
		}
		String expectPw = password == null ? "" : password;
		if (!host.equals(parsed.getHost())
			|| port != parsed.getPort()
			|| database != parsed.getDatabase()
			|| !expectPw.equals(passwordOf(parsed))) {
			throw new IllegalStateException(
				"jetcache Redis URI 回解析与 spring.data.redis 不一致（主机/端口/库/口令），已拒绝启动");
		}
	}

	/**
	 * 取回解析出的口令，没有口令返回空串。Lettuce 7 去掉了 {@code RedisURI.getPassword()}，口令只能从凭据提供者里取；
	 * 从 URI 解析出来的是静态凭据，这里的 {@code block()} 立即返回、不访问网络。
	 */
	private static String passwordOf(RedisURI parsed) {
		RedisCredentials credentials = parsed.getCredentialsProvider().resolveCredentials().block();
		if (credentials == null || credentials.getPassword() == null) {
			return "";
		}
		return new String(credentials.getPassword());
	}
}
