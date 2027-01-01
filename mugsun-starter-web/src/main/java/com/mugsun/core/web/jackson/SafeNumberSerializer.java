package com.mugsun.core.web.jackson;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.jdk.NumberSerializer;

import java.math.BigInteger;

/**
 * 大整数序列化（Jackson 3）：数值超出项目约定的数字边界（±2^53）时输出为字符串，规避雪花主键在前端丢失精度；
 * 边界内的数值仍按数字输出，不影响分页总数、状态码等常规字段。
 */
public class SafeNumberSerializer extends NumberSerializer {

	/** 项目约定的数字上界 2^53 */
	private static final long JS_MAX_SAFE = 1L << 53;
	/** 项目约定的数字下界 -2^53 */
	private static final long JS_MIN_SAFE = -(1L << 53);
	private static final BigInteger JS_MAX_SAFE_INTEGER = BigInteger.valueOf(JS_MAX_SAFE);
	private static final BigInteger JS_MIN_SAFE_INTEGER = BigInteger.valueOf(JS_MIN_SAFE);

	public static final SafeNumberSerializer INSTANCE = new SafeNumberSerializer(Number.class);

	public SafeNumberSerializer(Class<? extends Number> rawType) {
		super(rawType);
	}

	@Override
	public void serialize(Number value, JsonGenerator gen, SerializationContext provider) throws JacksonException {
		if (value instanceof BigInteger big
			&& (big.compareTo(JS_MIN_SAFE_INTEGER) < 0 || big.compareTo(JS_MAX_SAFE_INTEGER) > 0)) {
			gen.writeString(big.toString());
			return;
		}
		long longValue = value.longValue();
		if (longValue < JS_MIN_SAFE || longValue > JS_MAX_SAFE) {
			gen.writeString(value.toString());
		} else {
			super.serialize(value, gen, provider);
		}
	}
}
