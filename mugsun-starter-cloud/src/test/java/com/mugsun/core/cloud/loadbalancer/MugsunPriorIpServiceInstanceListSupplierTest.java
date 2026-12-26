package com.mugsun.core.cloud.loadbalancer;

import com.mugsun.core.cloud.config.MugsunCloudProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证开发期 {@link MugsunPriorIpServiceInstanceListSupplier} 优先 IP 匹配与未命中自动回退。
 */
@DisplayName("开发期优先 IP LoadBalancer 路由测试")
class MugsunPriorIpServiceInstanceListSupplierTest {

	private static ServiceInstance instance(String id, String host, int port) {
		return new DefaultServiceInstance(id, "mugsun-system", host, port, false);
	}

	private static ServiceInstanceListSupplier staticSupplier(List<ServiceInstance> instances) {
		return new ServiceInstanceListSupplier() {
			@Override
			public String getServiceId() {
				return "mugsun-system";
			}

			@Override
			public Flux<List<ServiceInstance>> get() {
				return Flux.just(instances);
			}
		};
	}

	@Test
	@DisplayName("命中 prior-ip-pattern 时仅返回匹配实例")
	void prefersMatchingPriorIpInstances() {
		List<ServiceInstance> all = List.of(
			instance("remote-1", "10.0.1.10", 8101),
			instance("dev-1", "192.0.2.10", 8101),
			instance("dev-2", "192.0.2.20", 8101)
		);
		MugsunCloudProperties.LoadBalancer props = new MugsunCloudProperties.LoadBalancer();
		props.setPriorIpPattern(List.of("192.0.2.*"));

		ServiceInstanceListSupplier supplier = MugsunPriorIpServiceInstanceListSupplier.wrap(
			staticSupplier(all), props);

		List<ServiceInstance> chosen = supplier.get().blockFirst();
		assertThat(chosen).extracting(ServiceInstance::getHost)
			.containsExactly("192.0.2.10", "192.0.2.20");
	}

	@Test
	@DisplayName("无任何实例匹配 prior-ip-pattern 时回退返回全量健康实例（不 503）")
	void fallsBackToAllInstancesWhenNoMatch() {
		List<ServiceInstance> all = List.of(
			instance("remote-1", "10.0.1.10", 8101),
			instance("remote-2", "10.0.1.11", 8101)
		);
		MugsunCloudProperties.LoadBalancer props = new MugsunCloudProperties.LoadBalancer();
		props.setPriorIpPattern(List.of("198.51.100.*"));

		ServiceInstanceListSupplier supplier = MugsunPriorIpServiceInstanceListSupplier.wrap(
			staticSupplier(all), props);

		assertThat(supplier.get().blockFirst()).hasSize(2);
	}

	@Test
	@DisplayName("priorIpEnabled=false 或 pattern 为空时原样透传")
	void passesThroughWhenDisabledOrEmpty() {
		List<ServiceInstance> all = List.of(
			instance("remote-1", "10.0.1.10", 8101),
			instance("dev-1", "192.0.2.10", 8101)
		);
		MugsunCloudProperties.LoadBalancer disabled = new MugsunCloudProperties.LoadBalancer();
		disabled.setPriorIpEnabled(false);
		disabled.setPriorIpPattern(List.of("192.0.2.*"));

		assertThat(MugsunPriorIpServiceInstanceListSupplier.wrap(staticSupplier(all), disabled).get().blockFirst())
			.hasSize(2);

		MugsunCloudProperties.LoadBalancer empty = new MugsunCloudProperties.LoadBalancer();
		assertThat(MugsunPriorIpServiceInstanceListSupplier.wrap(staticSupplier(all), empty).get().blockFirst())
			.hasSize(2);
	}
}
