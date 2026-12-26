package com.mugsun.core.cloud.loadbalancer;

import com.mugsun.core.cloud.config.MugsunCloudProperties;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.Request;
import org.springframework.cloud.loadbalancer.core.DelegatingServiceInstanceListSupplier;
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier;
import org.springframework.util.PatternMatchUtils;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 开发期优先 IP 路由的实例列表装饰器：当配置了 {@code mugsun.cloud.loadbalancer.prior-ip-pattern} 时，
 * 优先筛选主机/IP 匹配通配符的实例；若无任何实例命中，则自动回退返回全量健康实例（绝不因未命中而 503），
 * 并可与任意下游 LoadBalancer（如灰度泳道选择器、轮询均衡器）无损组合。
 */
public class MugsunPriorIpServiceInstanceListSupplier extends DelegatingServiceInstanceListSupplier {

	private final MugsunCloudProperties.LoadBalancer properties;

	/**
	 * 创建优先 IP 路由实例列表装饰器。
	 *
	 * @param delegate   下游实例列表提供器
	 * @param properties LoadBalancer 优先 IP 路由配置
	 */
	public MugsunPriorIpServiceInstanceListSupplier(ServiceInstanceListSupplier delegate,
			MugsunCloudProperties.LoadBalancer properties) {
		super(delegate);
		this.properties = properties;
	}

	/**
	 * 便捷包装方法：便于与下游自定义 LoadBalancer（如灰度泳道选择器）组合。
	 *
	 * @param delegate   下游实例列表提供器
	 * @param properties LoadBalancer 优先 IP 路由配置
	 * @return 包装后的实例列表提供器
	 */
	public static ServiceInstanceListSupplier wrap(ServiceInstanceListSupplier delegate,
			MugsunCloudProperties.LoadBalancer properties) {
		return new MugsunPriorIpServiceInstanceListSupplier(delegate, properties);
	}

	@Override
	public Flux<List<ServiceInstance>> get() {
		return getDelegate().get().map(this::filterByPriorIp);
	}

	@Override
	public Flux<List<ServiceInstance>> get(Request request) {
		return getDelegate().get(request).map(this::filterByPriorIp);
	}

	List<ServiceInstance> filterByPriorIp(List<ServiceInstance> instances) {
		if (instances == null || instances.isEmpty() || !properties.isPriorIpEnabled()) {
			return instances;
		}
		List<String> patterns = properties.getPriorIpPattern();
		if (patterns == null || patterns.isEmpty()) {
			return instances;
		}
		String[] patternArray = patterns.toArray(String[]::new);
		List<ServiceInstance> matched = instances.stream()
			.filter(instance -> instance.getHost() != null
				&& PatternMatchUtils.simpleMatch(patternArray, instance.getHost()))
			.toList();
		return matched.isEmpty() ? instances : matched;
	}
}
