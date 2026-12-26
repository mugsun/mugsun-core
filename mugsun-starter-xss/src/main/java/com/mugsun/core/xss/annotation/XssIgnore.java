package com.mugsun.core.xss.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 跳过 XSS 自动净化：可标注在 Controller 类、接口方法或请求 DTO 字符串字段上（如富文本、代码模板、Markdown）。
 */
@Documented
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
public @interface XssIgnore {
}
