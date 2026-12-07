package com.mugsun.core.mq.config;

import com.mugsun.core.mq.annotation.MqListener;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import com.mugsun.core.mq.transport.LocalMqTransport;
import com.mugsun.core.mq.transport.MqConsumer;
import com.mugsun.core.mq.transport.MqTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class MugsunMqAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunMqAutoConfiguration.class));

	@Test
	void disabledByDefault() {
		runner.run(context -> {
			assertThat(context).doesNotHaveBean(MqTemplate.class);
			assertThat(context).doesNotHaveBean(MqTransport.class);
		});
	}

	@Test
	void enablesLocalTransportAndDeliversToAnnotatedListenersWithTagFilter() {
		runner.withPropertyValues("mugsun.mq.enabled=true", "mugsun.mq.type=local", "mugsun.mq.topic-prefix=test:")
			.withUserConfiguration(ListenerConfig.class)
			.run(context -> {
				assertThat(context).hasSingleBean(MqTemplate.class);
				assertThat(context).hasSingleBean(LocalMqTransport.class);

				MqTemplate template = context.getBean(MqTemplate.class);
				SampleListener listener = context.getBean(SampleListener.class);

				template.send("order.events", "created", "{\"id\":1}");
				template.send("order.events", "cancelled", "{\"id\":2}");

				assertThat(listener.all).hasSize(2);
				assertThat(listener.all.get(0).topic()).isEqualTo("test:order.events");
				assertThat(listener.createdOnly).extracting(MqMessage::payload).containsExactly("{\"id\":1}");
			});
	}

	@Test
	void failsFastWhenRedisRequiredButMissing() {
		runner.withPropertyValues("mugsun.mq.enabled=true", "mugsun.mq.type=redis")
			.run(context -> assertThat(context).hasFailed()
				.getFailure().hasMessageContaining("mugsun.mq.type=redis"));
	}

	@Test
	void allowsCustomTransportOverride() {
		runner.withPropertyValues("mugsun.mq.enabled=true")
			.withUserConfiguration(CustomTransportConfig.class)
			.run(context -> {
				assertThat(context).hasSingleBean(MqTransport.class);
				assertThat(context.getBean(MqTransport.class)).isInstanceOf(CustomTransport.class);
			});
	}

	@Configuration
	static class ListenerConfig {
		@Bean
		SampleListener sampleListener() {
			return new SampleListener();
		}
	}

	static class SampleListener {
		final List<MqMessage> all = new CopyOnWriteArrayList<>();
		final List<MqMessage> createdOnly = new CopyOnWriteArrayList<>();

		@MqListener(topic = "order.events")
		public void onAll(MqMessage message) {
			all.add(message);
		}

		@MqListener(topic = "order.events", tag = "created")
		public void onCreated(MqMessage message) {
			createdOnly.add(message);
		}
	}

	@Configuration
	static class CustomTransportConfig {
		@Bean
		MqTransport customTransport() {
			return new CustomTransport();
		}
	}

	static class CustomTransport implements MqTransport {
		@Override
		public String send(MqMessage message) {
			return "custom-" + message.id();
		}

		@Override
		public void subscribe(String topic, MqConsumer consumer) {
		}
	}
}
