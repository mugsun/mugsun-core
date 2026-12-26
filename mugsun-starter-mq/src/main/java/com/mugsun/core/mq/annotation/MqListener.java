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

	/** 可选消费组名：留空使用 {@code mugsun.mq.consumer-group} 默认组；同组内多实例竞争消费，不同组各自全量消费 */
	String group() default "";

	/** 可选标签过滤：留空表示接收该主题的全部消息 */
	String tag() default "";
}
