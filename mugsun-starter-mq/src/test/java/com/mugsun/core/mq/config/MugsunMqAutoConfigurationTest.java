package com.mugsun.core.mq.config;

import com.mugsun.core.mq.annotation.MqListener;
import com.mugsun.core.mq.message.MqMessage;
import com.mugsun.core.mq.template.MqTemplate;
import com.mugsun.core.mq.transport.LocalMqTransport;
import com.mugsun.core.mq.transport.MqConsumer;
import com.mugsun.core.mq.transport.MqTransport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

	private static Map<String, MqConsumer> registerGroups(Object... listeners) {
		Map<String, MqConsumer> groups = new HashMap<>();
		MqTemplate mq = new MqTemplate(new CustomTransport() {
			@Override
			public void subscribe(String topic, MqConsumer consumer) {
				subscribe(topic, "default", consumer);
			}

			@Override
			public void subscribe(String topic, String group, MqConsumer consumer) {
				assertThat(groups.put(group, consumer)).as(group).isNull();
			}
		}, "");
		for (Object listener : listeners) {
			var beans = new StaticListableBeanFactory(Map.of("listener", listener));
			new MqListenerRegistrar(beans, mq).afterSingletonsInstantiated();
		}
		return groups;
	}

	@Test
	void tagGroupsAreCollisionFreeAndBoundedAcrossIndependentRegistrars() {
		List<String> received = new CopyOnWriteArrayList<>();
		Object first = new Object() {
			@MqListener(topic = "orders", tag = "order.paid")
			public void dot(MqMessage message) { received.add("dot"); }
		};
		Object second = new Object() {
			@MqListener(topic = "orders", tag = "order:paid")
			public void colon(MqMessage message) { received.add("colon"); }

			@MqListener(topic = "orders", tag = "order_paid")
			public void underscore(MqMessage message) { }

			@MqListener(topic = "orders", tag = "order~paid")
			public void tilde(MqMessage message) { }

			@MqListener(topic = "orders", tag = " order.paid ")
			public void spaces(MqMessage message) { }

			@MqListener(topic = "orders", tag = "支付完成通知超长中文标签用于检验组名定长不会无限膨胀")
			public void unicodeLong(MqMessage message) { }

			@MqListener(topic = "orders")
			public void all(MqMessage message) { }

			@MqListener(topic = "orders", tag = "order.paid", group = "explicit")
			public void explicit(MqMessage message) { }
		};
		Map<String, MqConsumer> groups = registerGroups(first, second);
		assertThat(groups).hasSize(8)
			.containsKeys("default", "explicit", "tag-order_paid",
				MqListenerRegistrar.tagGroup("order.paid"),
				MqListenerRegistrar.tagGroup("order:paid"),
				MqListenerRegistrar.tagGroup("order~paid"),
				MqListenerRegistrar.tagGroup(" order.paid "),
				MqListenerRegistrar.tagGroup("支付完成通知超长中文标签用于检验组名定长不会无限膨胀"));
		assertThat(groups.keySet()).allSatisfy(g -> assertThat(g.length()).isLessThanOrEqualTo(52));
		for (String tag : List.of("order.paid", "order:paid")) {
			groups.values().forEach(consumer -> consumer.onMessage(MqMessage.of("orders", "{}").withTag(tag)));
		}
		assertThat(received).containsExactly("dot", "colon");
	}

	@Test
	void whitespaceTagsHaveIndependentGroupsAndOnlyEmptyTagIsWildcard() {
		List<String> received = new CopyOnWriteArrayList<>();
		Object space = new Object() {
			@MqListener(topic = "orders", tag = " ")
			public void space(MqMessage message) { received.add("space:" + message.tag()); }
		};
		Object tab = new Object() {
			@MqListener(topic = "orders", tag = "\t")
			public void tab(MqMessage message) { received.add("tab:" + message.tag()); }
		};
		Object ideographic = new Object() {
			@MqListener(topic = "orders", tag = "\u3000")
			public void ideographic(MqMessage message) { received.add("ideographic:" + message.tag()); }
		};
		Object wildcard = new Object() {
			@MqListener(topic = "orders")
			public void all(MqMessage message) { received.add("all:" + message.tag()); }
		};
		Map<String, MqConsumer> groups = registerGroups(space, tab, ideographic, wildcard);
		assertThat(groups).containsOnlyKeys(
			MqListenerRegistrar.tagGroup(" "),
			MqListenerRegistrar.tagGroup("\t"),
			MqListenerRegistrar.tagGroup("\u3000"),
			"default");
		for (String tag : List.of(" ", "\t", "\u3000", "")) {
			groups.values().forEach(consumer -> consumer.onMessage(MqMessage.of("orders", "{}").withTag(tag)));
		}
		assertThat(received).containsExactlyInAnyOrder("space: ", "tab:\t", "ideographic:\u3000",
			"all: ", "all:\t", "all:\u3000", "all:");
	}

	@Test
	void checkedLocalDeliveryRequiresAMatchingTag() {
		MqTemplate mq = new MqTemplate(new LocalMqTransport(), "");
		SampleListener listener = new SampleListener();
		var beans = new StaticListableBeanFactory(Map.of("listener", new Object() {
			@MqListener(topic = "orders", tag = "created")
			public void created(MqMessage message) { listener.onCreated(message); }
		}));
		new MqListenerRegistrar(beans, mq).afterSingletonsInstantiated();
		MqMessage message = MqMessage.of("orders", "{}");
		assertThatThrownBy(() -> mq.sendChecked(message.withTag("paid"))).isInstanceOf(IllegalStateException.class);
		assertThat(mq.sendChecked(message.withTag("created"))).isEqualTo(message.id());
		assertThat(listener.createdOnly).hasSize(1);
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
				MqMessage message = MqMessage.of("orders", "{}");
				assertThat(context.getBean(MqTemplate.class).sendChecked(message)).isEqualTo("custom-" + message.id());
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
