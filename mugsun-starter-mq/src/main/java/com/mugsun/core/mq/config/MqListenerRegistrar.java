package com.mugsun.core.mq.config;

import com.mugsun.core.mq.annotation.MqListener;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * 扫描容器内标注了 {@link MqListener} 的方法，按主题、消费组与标签自动向 {@link MqTemplate} 登记订阅。
 */
public class MqListenerRegistrar implements SmartInitializingSingleton {

	private final ListableBeanFactory beanFactory;
	private final MqTemplate mqTemplate;

	public MqListenerRegistrar(ListableBeanFactory beanFactory, MqTemplate mqTemplate) {
		this.beanFactory = beanFactory;
		this.mqTemplate = mqTemplate;
	}

	@Override
	public void afterSingletonsInstantiated() {
		for (String beanName : beanFactory.getBeanNamesForType(Object.class, false, false)) {
			Object bean = beanFactory.getBean(beanName);
			Class<?> targetClass = AopUtils.getTargetClass(bean);
			Map<Method, MqListener> methods = MethodIntrospector.selectMethods(targetClass,
				(MethodIntrospector.MetadataLookup<MqListener>) method ->
					AnnotatedElementUtils.findMergedAnnotation(method, MqListener.class));
			methods.forEach((method, annotation) -> register(bean, method, annotation));
		}
	}

	private void register(Object bean, Method method, MqListener annotation) {
		if (method.getParameterCount() != 1 || !MqMessage.class.isAssignableFrom(method.getParameterTypes()[0])) {
			throw new IllegalStateException("@MqListener 方法必须仅接受一个 MqMessage 参数：" + method);
		}
		ReflectionUtils.makeAccessible(method);
		String expectedTag = annotation.tag();
		mqTemplate.subscribe(annotation.topic(), annotation.group(), message -> {
			if (!expectedTag.isEmpty() && !expectedTag.equals(message.tag())) {
				return;
			}
			ReflectionUtils.invokeMethod(method, bean, message);
		});
	}
}
