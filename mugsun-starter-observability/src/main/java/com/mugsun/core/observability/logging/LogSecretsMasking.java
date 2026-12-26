package com.mugsun.core.observability.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.core.spi.AppenderAttachable;
import ch.qos.logback.core.spi.ConfigurationEventListener;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.SpringApplicationEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.event.SmartApplicationListener;

import java.util.Iterator;

/**
 * 日志出口凭证脱敏装配器：为每个 {@link LayoutWrappingEncoder}（含控制台、文件、异步嵌套及 Spring Boot 4
 * 原生结构化 JSON Layout）自动包裹 {@link MaskedLayout}。
 * <p>通过 {@code META-INF/spring.factories} 登记为 {@code ApplicationListener}，引入
 * {@code mugsun-starter-observability} 的单体与微服务应用均可自动生效，不设关闭开关：
 * <ul>
 * <li>应用启动各阶段（排在 {@link LoggingApplicationListener} 之后）重包所有出口，覆盖早期启动与 Boot 重建日志后的出口；</li>
 * <li>注册 Logback {@link ConfigurationEventListener}，应对运行中或 Nacos 客户端二次加载配置新增的出口。</li>
 * </ul>
 */
public class LogSecretsMasking implements SmartApplicationListener {

	/**
	 * Logback 配置变更监听：已包裹过的 Layout 会跳过，重复触发幂等无副作用。
	 */
	static final ConfigurationEventListener AFTER_CONFIGURED = event -> wrapAll();

	@Override
	public boolean supportsEventType(Class<? extends ApplicationEvent> eventType) {
		return SpringApplicationEvent.class.isAssignableFrom(eventType);
	}

	@Override
	public int getOrder() {
		return LoggingApplicationListener.DEFAULT_ORDER + 1;
	}

	@Override
	public void onApplicationEvent(ApplicationEvent event) {
		install();
	}

	/**
	 * 为当前 Logback 中全部未包裹的 {@link LayoutWrappingEncoder} 装上脱敏层，并注册配置变更监听器。
	 * 若当前日志实现不是 Logback 则不做任何处理。
	 *
	 * @return 本次新包裹的 Appender 数量
	 */
	public static int install() {
		if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
			return 0;
		}
		context.removeConfigurationEventListener(AFTER_CONFIGURED);
		context.addConfigurationEventListener(AFTER_CONFIGURED);
		return wrapAll();
	}

	private static synchronized int wrapAll() {
		if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
			return 0;
		}
		int wrapped = 0;
		for (Logger logger : context.getLoggerList()) {
			wrapped += wrap(logger.iteratorForAppenders());
		}
		return wrapped;
	}

	@SuppressWarnings("unchecked")
	private static int wrap(Iterator<Appender<ILoggingEvent>> appenders) {
		int wrapped = 0;
		while (appenders.hasNext()) {
			Appender<ILoggingEvent> appender = appenders.next();
			if (appender instanceof AppenderAttachable<?> attachable) {
				wrapped += wrap(((AppenderAttachable<ILoggingEvent>) attachable).iteratorForAppenders());
			}
			if (appender instanceof OutputStreamAppender<ILoggingEvent> out
					&& out.getEncoder() instanceof LayoutWrappingEncoder<ILoggingEvent> encoder) {
				Layout<ILoggingEvent> layout = encoder.getLayout();
				if (layout != null && !(layout instanceof MaskedLayout)) {
					out.setEncoder(masking(encoder, layout, out));
					wrapped++;
				}
			}
		}
		return wrapped;
	}

	private static LayoutWrappingEncoder<ILoggingEvent> masking(LayoutWrappingEncoder<ILoggingEvent> original,
			Layout<ILoggingEvent> layout, Appender<ILoggingEvent> appender) {
		LayoutWrappingEncoder<ILoggingEvent> encoder = new LayoutWrappingEncoder<>();
		encoder.setContext(original.getContext());
		encoder.setParent(appender);
		encoder.setCharset(original.getCharset());
		encoder.setLayout(new MaskedLayout(layout));
		encoder.start();
		return encoder;
	}
}
