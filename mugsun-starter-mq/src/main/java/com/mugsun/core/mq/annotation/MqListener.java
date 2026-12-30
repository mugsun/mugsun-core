package com.mugsun.core.mq.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明消息消费方法：标注在 Spring Bean 的单参（{@link com.mugsun.core.mq.message.MqMessage}）方法上，
 * 容器就绪后由 {@code MqListenerRegistrar} 自动向当前 {@code MqTransport} 订阅。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface MqListener {

	/** 订阅的主题名（不包含 {@code mugsun.mq.topic-prefix} 前缀） */
	String topic();

	/** 组名留空时，有标签按原始标签派生组名，无标签使用默认组；显式同组内多实例竞争消费。 */
	String group() default "";

	/** 仅空字符串接收主题的全部消息；其他标签按原值精确匹配，包括纯空白标签。 */
	String tag() default "";
}
