package com.mugsun.core.mq.config;

import com.mugsun.core.mq.annotation.MqListener;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import com.mugsun.core.mq.transport.MqConsumer;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * 扫描容器内标注了 {@link MqListener} 的方法，按主题、消费组与标签自动向 {@link MqTemplate} 登记订阅。
 */
public class MqListenerRegistrar implements SmartInitializingSingleton {

	private static final int MAX_PLAIN_TAG_LEN = 48;
	private static final int MAX_HASH_PREFIX_LEN = 20;
	private static final int HASH_HEX_LEN = 16;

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
		// 标签不符时消费方只是静默返回、整条仍被确认：同主题同默认组下别的服务只听另一个标签时，
		// 拿到不匹配消息的那个服务确认掉，真正的消费者永远看不到。故未显式写组时按标签派生组名，
		// 不同标签各走各的组、全量投递；显式写了组仍是竞争消费语义（同组多实例分摊，组内的人自己保证标签划分）
		String effectiveGroup = annotation.group();
		if ((effectiveGroup == null || effectiveGroup.isBlank()) && !expectedTag.isEmpty()) {
			effectiveGroup = tagGroup(expectedTag);
		}
		mqTemplate.subscribe(annotation.topic(), effectiveGroup, new MqConsumer() {
			@Override
			public boolean matches(MqMessage message) {
				return expectedTag.isEmpty() || expectedTag.equals(message.tag());
			}

			@Override
			public void onMessage(MqMessage message) {
				if (matches(message)) {
					ReflectionUtils.invokeMethod(method, bean, message);
				}
			}
		});
	}

	/**
	 * 按原始标签派生确定性消费组名：
	 * 仅含 {@code [A-Za-z0-9_-]} 且长度不超过 48 的标签保留原 {@code tag-<tag>} 形态以兼容存量消费组；
	 * 其余标签（含标点、空白、非 ASCII 或超长文本）使用有界可读前缀加 16 位 SHA-256 哈希后缀
	 * （{@code tag-[prefix]~<16hex>}），避免组名碰撞与无界膨胀。
	 *
	 * @param tag 非空标签原文
	 * @return 派生后的消费组名
	 */
	public static String tagGroup(String tag) {
		if (isPlainSafeTag(tag)) {
			return "tag-" + tag;
		}
		String prefix = sanitizePrefix(tag);
		String hash = sha256Prefix(tag);
		return prefix.isEmpty() ? "tag-~" + hash : "tag-" + prefix + "~" + hash;
	}

	private static boolean isPlainSafeTag(String tag) {
		if (tag.isEmpty() || tag.length() > MAX_PLAIN_TAG_LEN) {
			return false;
		}
		for (int i = 0; i < tag.length(); i++) {
			if (!isSafeAscii(tag.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	private static boolean isSafeAscii(char c) {
		return c == '-' || c == '_'
			|| (c >= '0' && c <= '9')
			|| (c >= 'A' && c <= 'Z')
			|| (c >= 'a' && c <= 'z');
	}

	private static String sanitizePrefix(String tag) {
		StringBuilder sb = new StringBuilder(Math.min(tag.length(), MAX_HASH_PREFIX_LEN));
		boolean lastUnderscore = false;
		for (int i = 0; i < tag.length() && sb.length() < MAX_HASH_PREFIX_LEN; i++) {
			char c = tag.charAt(i);
			if (isSafeAscii(c)) {
				sb.append(c);
				lastUnderscore = (c == '_');
			} else if (sb.length() > 0 && !lastUnderscore) {
				sb.append('_');
				lastUnderscore = true;
			}
		}
		int end = sb.length();
		while (end > 0 && sb.charAt(end - 1) == '_') {
			end--;
		}
		return sb.substring(0, end);
	}

	private static String sha256Prefix(String value) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
				.digest(value.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest, 0, HASH_HEX_LEN / 2);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 不可用", e);
		}
	}
}
