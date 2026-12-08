package com.mugsun.core.xss.web;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;
import com.mugsun.core.xss.annotation.XssIgnore;
import com.mugsun.core.xss.core.XssRequestContext;
import com.mugsun.core.xss.core.XssSanitizer;

import java.io.IOException;

/**
 * Jackson 字符串反序列化净化器：仅在 {@link XssRequestContext#isActive()} 为真且目标字段未标 {@link XssIgnore} 时生效，
 * 不会影响内部 RPC、定时任务或 Redis 缓存反序列化。
 */
public class XssStringDeserializer extends StdScalarDeserializer<String> implements ContextualDeserializer {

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
	public String deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
		String raw = StringDeserializer.instance.deserialize(p, ctxt);
		if (ignored || raw == null || !XssRequestContext.isActive()) {
			return raw;
		}
		return sanitizer.clean(raw);
	}

	@Override
	public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
		if (property != null && property.getAnnotation(XssIgnore.class) != null) {
			return new XssStringDeserializer(sanitizer, true);
		}
		return this;
	}
}
