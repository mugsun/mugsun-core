package com.mugsun.core.tx.config;

import com.mugsun.core.tx.annotation.DistributedTx;
import com.mugsun.core.tx.context.TxContext;
import com.mugsun.core.tx.coordinator.LocalTxCoordinator;
import com.mugsun.core.tx.coordinator.TxAction;
import com.mugsun.core.tx.coordinator.TxCoordinator;
import com.mugsun.core.tx.coordinator.TxSpec;
import com.mugsun.core.tx.hook.TransactionHooks;
import com.mugsun.core.tx.template.TxTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MugsunTxAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(MugsunTxAutoConfiguration.class));

	@Test
	void disabledByDefault() {
		runner.run(context -> {
			assertThat(context).doesNotHaveBean(TxTemplate.class);
			assertThat(context).doesNotHaveBean(TxCoordinator.class);
			assertThat(context).doesNotHaveBean(TransactionHooks.class);
		});
	}

	@Test
	void customHooksTakePrecedence() {
		TransactionHooks hooks = new TransactionHooks();
		runner.withPropertyValues("mugsun.tx.enabled=true", "mugsun.tx.mode=local")
			.withBean(TransactionHooks.class, () -> hooks)
			.run(context -> {
				assertThat(context).hasSingleBean(TransactionHooks.class);
				assertThat(context.getBean(TransactionHooks.class)).isSameAs(hooks);
			});
	}

	@Test
	void enablesLocalCoordinatorAndBindsXidAroundAnnotation() {
		runner.withPropertyValues("mugsun.tx.enabled=true", "mugsun.tx.mode=local")
			.withUserConfiguration(TxServiceConfig.class)
			.run(context -> {
				assertThat(context).hasSingleBean(LocalTxCoordinator.class);
				assertThat(context).hasSingleBean(TransactionHooks.class);
				DemoTxService service = context.getBean(DemoTxService.class);

				String seenXid = service.runInTx();
				assertThat(seenXid).startsWith("local-");
				assertThat(TxContext.currentXid()).isNull();

				assertThatThrownBy(service::failInTx).isInstanceOf(IllegalStateException.class);
				assertThat(TxContext.currentXid()).isNull();
			});
	}

	@Test
	void failsFastWhenSeataRequiredButMissing() {
		runner.withPropertyValues("mugsun.tx.enabled=true", "mugsun.tx.mode=seata")
			.run(context -> assertThat(context).hasFailed()
				.getFailure().hasMessageContaining("mugsun.tx.mode=seata"));
	}

	@Test
	void allowsCustomCoordinatorOverride() {
		runner.withPropertyValues("mugsun.tx.enabled=true")
			.withUserConfiguration(CustomCoordinatorConfig.class)
			.run(context -> {
				DemoTxService service = context.getBean(DemoTxService.class);
				CustomCoordinator coordinator = context.getBean(CustomCoordinator.class);
				service.runInTx();
				assertThat(coordinator.lastSpec.get().name()).isEqualTo("demo-tx");
				assertThat(coordinator.lastSpec.get().timeoutSeconds()).isEqualTo(30);
			});
	}

	@Configuration
	@EnableAspectJAutoProxy
	static class TxServiceConfig {
		@Bean
		DemoTxService demoTxService() {
			return new DemoTxService();
		}
	}

	static class DemoTxService {
		@DistributedTx(name = "demo-tx", timeoutSeconds = 30)
		public String runInTx() {
			return TxContext.currentXid();
		}

		@DistributedTx
		public void failInTx() {
			throw new IllegalStateException("boom");
		}
	}

	@Configuration
	@EnableAspectJAutoProxy
	static class CustomCoordinatorConfig {
		@Bean
		CustomCoordinator customCoordinator() {
			return new CustomCoordinator();
		}

		@Bean
		DemoTxService demoTxService() {
			return new DemoTxService();
		}
	}

	static class CustomCoordinator implements TxCoordinator {
		final AtomicReference<TxSpec> lastSpec = new AtomicReference<>();

		@Override
		public <T> T execute(TxSpec spec, TxAction<T> action) throws Throwable {
			lastSpec.set(spec);
			String prev = TxContext.bind("custom-xid");
			try {
				return action.execute();
			} finally {
				TxContext.restore(prev);
			}
		}

		@Override
		public String currentXid() {
			return TxContext.currentXid();
		}
	}
}
