package com.mugsun.core.web.jackson;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 大整数序列化（Jackson 3）：雪花主键（19 位）必须以字符串出参，否则前端 JS 精度截断会导致改错行。
 * 同时不能把普通数值（总数、状态码）也变成字符串，避免前端比较逻辑失效。
 */
class SafeNumberModuleTest {

	private JsonMapper mapper;

	/** 承载各类数值字段的出参样例 */
	static class Payload {
		public Long id;
		public long count;
		public BigInteger big;
		public Integer status;
	}

	@BeforeEach
	void setUp() {
		mapper = JsonMapper.builder().addModule(new SafeNumberModule()).build();
	}

	private String json(Payload p) {
		return mapper.writeValueAsString(p);
	}

	@Test
	@DisplayName("雪花级 Long（19 位）序列化为字符串")
	void snowflakeIdBecomesString() {
		Payload p = new Payload();
		p.id = 1_957_432_109_876_543_210L;

		assertThat(json(p)).contains("\"id\":\"1957432109876543210\"");
	}

	@Test
	@DisplayName("安全范围内的 Long 仍是数字")
	void smallLongStaysNumber() {
		Payload p = new Payload();
		p.id = 1024L;

		assertThat(json(p)).contains("\"id\":1024").doesNotContain("\"id\":\"1024\"");
	}

	@Test
	@DisplayName("2^53 边界内按数字、超界按字符串")
	void boundaryAt2Pow53() {
		long safe = 1L << 53;
		Payload inside = new Payload();
		inside.id = safe;
		assertThat(json(inside)).contains("\"id\":9007199254740992");

		Payload outside = new Payload();
		outside.id = safe + 1;
		assertThat(json(outside)).contains("\"id\":\"9007199254740993\"");
	}

	@Test
	@DisplayName("负向超界同样转字符串")
	void negativeOutOfRangeBecomesString() {
		Payload p = new Payload();
		p.id = -(1L << 53) - 1;

		assertThat(json(p)).contains("\"id\":\"-9007199254740993\"");
	}

	@Test
	@DisplayName("基本类型 long 与 BigInteger 同样生效")
	void primitiveLongAndBigInteger() {
		Payload p = new Payload();
		p.count = 1_957_432_109_876_543_210L;
		p.big = new BigInteger("1957432109876543211");

		String out = json(p);
		assertThat(out).contains("\"count\":\"1957432109876543210\"");
		assertThat(out).contains("\"big\":\"1957432109876543211\"");
	}

	@Test
	@DisplayName("BigInteger 超出 64 位时仍按字符串输出，不被 longValue 截断")
	void hugeBigIntegerDoesNotTruncate() {
		Payload p = new Payload();
		p.big = BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE);
		assertThat(json(p)).contains("\"big\":\"18446744073709551617\"");

		p.big = BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE).negate();
		assertThat(json(p)).contains("\"big\":\"-18446744073709551617\"");
	}

	@Test
	@DisplayName("BigInteger 的 64 位边界与安全范围分别正确处理")
	void bigIntegerBoundaries() {
		Payload p = new Payload();
		p.id = 1L << 53;
		p.big = BigInteger.valueOf(1L << 53);
		String positiveBoundary = json(p);
		assertThat(positiveBoundary).contains("\"id\":9007199254740992");
		assertThat(positiveBoundary).contains("\"big\":9007199254740992");

		p.id = -(1L << 53);
		p.big = BigInteger.valueOf(-(1L << 53));
		String negativeBoundary = json(p);
		assertThat(negativeBoundary).contains("\"id\":-9007199254740992");
		assertThat(negativeBoundary).contains("\"big\":-9007199254740992");

		p.big = BigInteger.ONE.shiftLeft(63);
		assertThat(json(p)).contains("\"big\":\"9223372036854775808\"");
		p.big = BigInteger.ONE.shiftLeft(63).negate().subtract(BigInteger.ONE);
		assertThat(json(p)).contains("\"big\":\"-9223372036854775809\"");

		p.big = BigInteger.valueOf(9007199254740991L);
		assertThat(json(p)).contains("\"big\":9007199254740991");
		p.big = BigInteger.valueOf(-9007199254740991L);
		assertThat(json(p)).contains("\"big\":-9007199254740991");
	}

	@Test
	@DisplayName("Integer 字段不受影响（状态码仍为数字）")
	void integerUntouched() {
		Payload p = new Payload();
		p.status = 200;

		assertThat(json(p)).contains("\"status\":200");
	}

	@Test
	@DisplayName("null 值仍序列化为 null，不被转成字符串")
	void nullStaysNull() {
		Payload p = new Payload();

		assertThat(json(p)).contains("\"id\":null");
	}

	@Test
	@DisplayName("字符串出参可被前端原样回传并反序列化回 Long")
	void stringIdCanBeDeserializedBack() {
		Payload p = new Payload();
		p.id = 1_957_432_109_876_543_210L;

		Payload back = mapper.readValue(json(p), Payload.class);
		assertThat(back.id).isEqualTo(p.id);
	}
}
