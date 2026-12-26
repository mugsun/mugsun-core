package com.mugsun.core.observability.logging;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.spi.ConfigurationEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.logging.LoggingSystemProperty;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static com.mugsun.core.observability.logging.LogSecretsTest.REQUEST_DUMP;
import static com.mugsun.core.observability.logging.LogSecretsTest.TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 LogSecretsMasking 自动挂接到 SpringApplication 启动与 Logback 重载事件，
 * 控制台、文件、异步嵌套 Appender 输出均自动脱敏。
 */
@DisplayName("日志出口脱敏装配 LogSecretsMasking 测试")
@ExtendWith(OutputCaptureExtension.class)
class LogSecretsMaskingTest {

	private final Map<String, String> systemPropertiesBefore = new HashMap<>();

	@BeforeEach
	void resetLogbackBefore() {
		for (String name : System.getProperties().stringPropertyNames()) {
			systemPropertiesBefore.put(name, System.getProperty(name));
		}
		LoggingSystem.get(getClass().getClassLoader()).cleanUp();
		for (LoggingSystemProperty property : LoggingSystemProperty.values()) {
			System.clearProperty(property.getEnvironmentVariableName());
		}
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		context.removeConfigurationEventListener(LogSecretsMasking.AFTER_CONFIGURED);
		context.stop();
		resetToDefaults(context);
	}

	@AfterEach
	void restoreLogbackAfter() {
		LoggingSystem.get(getClass().getClassLoader()).cleanUp();
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		context.removeConfigurationEventListener(LogSecretsMasking.AFTER_CONFIGURED);
		context.stop();
		resetToDefaults(context);
		for (String name : System.getProperties().stringPropertyNames()) {
			if (!systemPropertiesBefore.containsKey(name)) {
				System.clearProperty(name);
			}
		}
		systemPropertiesBefore.forEach(System::setProperty);
	}

	private static void resetToDefaults(LoggerContext context) {
		try {
			context.reset();
			new ContextInitializer(context).autoConfig();
			context.start();
		} catch (Exception ex) {
			throw new IllegalStateException("logback 重置失败", ex);
		}
	}

	@Test
	@DisplayName("已在 META-INF/spring.factories 登记为 ApplicationListener")
	void registeredInSpringFactories() {
		assertThat(SpringFactoriesLoader.loadFactories(ApplicationListener.class, getClass().getClassLoader()))
			.hasAtLeastOneElementOfType(LogSecretsMasking.class);
	}

	@Test
	@DisplayName("真实启动 SpringApplication 后，控制台消息与异常堆栈中的凭证自动替换为 ***")
	void masksConsoleLogsAndExceptions(CapturedOutput output) {
		SpringApplication app = new SpringApplication(BareApp.class);
		app.setWebApplicationType(WebApplicationType.NONE);
		app.setBannerMode(Banner.Mode.OFF);
		app.setRegisterShutdownHook(false);

		try (ConfigurableApplicationContext ignored = app.run()) {
			Logger logger = LoggerFactory.getLogger("com.mugsun.test.masking");
			logger.error(REQUEST_DUMP);
			logger.error("请求失败", new IllegalStateException(REQUEST_DUMP));
		}

		assertThat(output.getAll()).doesNotContain(TOKEN);
		assertThat(output.getOut().lines().filter(l -> l.contains("headers={accessToken=***, app=unknown}")))
			.hasSize(2);
	}

	@Test
	@DisplayName("异步嵌套 FileAppender 在 Logback 配置变更通知后自动被包裹并脱敏，重复 install 幂等")
	void wrapsNestedAsyncFileAppenderOnReconfiguration(@TempDir Path tempDir) throws Exception {
		LogSecretsMasking.install();
		Path logFile = tempDir.resolve("nested.log");

		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		PatternLayoutEncoder encoder = new PatternLayoutEncoder();
		encoder.setContext(context);
		encoder.setCharset(StandardCharsets.UTF_8);
		encoder.setPattern("%msg%n");
		encoder.start();

		FileAppender<ch.qos.logback.classic.spi.ILoggingEvent> fileAppender = new FileAppender<>();
		fileAppender.setContext(context);
		fileAppender.setName("testFile");
		fileAppender.setFile(logFile.toString());
		fileAppender.setEncoder(encoder);
		fileAppender.start();

		AsyncAppender async = new AsyncAppender();
		async.setContext(context);
		async.setName("testAsync");
		async.addAppender(fileAppender);
		async.start();

		ch.qos.logback.classic.Logger target = context.getLogger("com.mugsun.test.async");
		target.setAdditive(false);
		target.addAppender(async);

		// 模拟中间件（如 Nacos 客户端）加载额外配置并触发 Logback 配置事件
		context.fireConfigurationEvent(ConfigurationEvent.newConfigurationEndedSuccessfullyEvent(this));

		// 重复调用 install 幂等（新包裹数为 0）
		assertThat(LogSecretsMasking.install()).isZero();

		target.error("url=/ws/message?token=" + TOKEN + " password=secret!123");
		async.stop();
		fileAppender.stop();

		String written = Files.readString(logFile, StandardCharsets.UTF_8);
		assertThat(written).doesNotContain(TOKEN).doesNotContain("secret!123")
			.contains("url=/ws/message?token=*** password=***");
	}

	@Configuration(proxyBeanMethods = false)
	static class BareApp {
	}
}
