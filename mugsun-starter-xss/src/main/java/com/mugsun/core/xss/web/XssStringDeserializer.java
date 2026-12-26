package com.mugsun.core.xss.web;

import com.mugsun.core.xss.annotation.XssIgnore;
import com.mugsun.core.xss.core.XssRequestContext;
import com.mugsun.core.xss.core.XssSanitizer;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.deser.std.StdScalarDeserializer;

/**
 * Jackson 3 字符串反序列化净化器：仅在 {@link XssRequestContext#isActive()} 为真且目标字段未标
 * {@link XssIgnore} 时生效，不会影响内部 RPC、定时任务或 Redis 缓存反序列化。
 */
public class XssStringDeserializer extends StdScalarDeserializer<String> {

	private final XssSanitizer sanitizer;
	private final boolean ignored;

	public XssStringDeserializer(XssSanitizer sanitizer) {
		this(sanitizer, false);
	}

	private XssStringDeserializer(XssSanitizer sanitizer, boolean ignored) {
		super(String.class);
		this.sanitizer = sanitizer;
		this.ignored = ignored;
	}

	@Override
	public String deserialize(JsonParser p, DeserializationContext ctxt) throws JacksonException {
		String raw = StringDeserializer.instance.deserialize(p, ctxt);
		if (ignored || raw == null || !XssRequestContext.isActive()) {
			return raw;
		}
		return sanitizer.clean(raw);
	}

	@Override
	public ValueDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
		if (property != null && property.getAnnotation(XssIgnore.class) != null) {
			return new XssStringDeserializer(sanitizer, true);
		}
		return this;
	}
}
