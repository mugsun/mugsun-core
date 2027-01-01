package com.mugsun.core.tx.config;

import com.mugsun.core.tx.aspect.DistributedTxAspect;
import com.mugsun.core.tx.coordinator.LocalTxCoordinator;
import com.mugsun.core.tx.coordinator.SeataTxCoordinator;
import com.mugsun.core.tx.coordinator.SpringTransactionBridge;
import com.mugsun.core.tx.coordinator.TxCoordinator;
import com.mugsun.core.tx.hook.TransactionHooks;
import com.mugsun.core.tx.template.TxTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.util.ClassUtils;

/**
 * 分布式事务自动配置：默认关闭，配置 {@code mugsun.tx.enabled=true} 后启用。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "mugsun.tx", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(TxProperties.class)
public class MugsunTxAutoConfiguration {

	private static final Logger log = LoggerFactory.getLogger(MugsunTxAutoConfiguration.class);

	private static final String SPRING_TX_MANAGER = "org.springframework.transaction.PlatformTransactionManager";

	@Bean
	@ConditionalOnMissingBean
	public TxCoordinator txCoordinator(TxProperties properties, BeanFactory beanFactory) {
		TxProperties.Mode mode = properties.getMode();
		ClassLoader classLoader = beanFactory instanceof ConfigurableBeanFactory configurable
			? configurable.getBeanClassLoader() : getClass().getClassLoader();
		if (mode == TxProperties.Mode.LOCAL) {
			return createLocalCoordinator(beanFactory, classLoader);
		}
		SeataTxCoordinator seata = SeataTxCoordinator.tryCreate(classLoader);
		if (seata != null) {
			return seata;
		}
		if (mode == TxProperties.Mode.SEATA) {
			throw new IllegalStateException("mugsun.tx.mode=seata，但类路径中未找到 Seata GlobalTransactionContext");
		}
		log.warn("未检测到 Seata 客户端，分布式事务使用本地协调器（支持真实 Spring 本地事务；跨库最终一致推荐使用 Transactional Outbox）");
		return createLocalCoordinator(beanFactory, classLoader);
	}

	private static LocalTxCoordinator createLocalCoordinator(BeanFactory beanFactory, ClassLoader classLoader) {
		SpringTransactionBridge bridge = ClassUtils.isPresent(SPRING_TX_MANAGER, classLoader)
			? SpringTransactionBridge.tryResolve(beanFactory) : null;
		return new LocalTxCoordinator(bridge);
	}

	/**
	 * 提供可注入的事务回调入口。
	 *
	 * @return 事务回调组件
	 */
	@Bean
	@ConditionalOnMissingBean
	public TransactionHooks transactionHooks() {
		return new TransactionHooks();
	}

	@Bean
	@ConditionalOnMissingBean
	public TxTemplate txTemplate(TxCoordinator coordinator, TxProperties properties) {
		return new TxTemplate(coordinator, properties.getDefaultTimeoutSeconds());
	}

	@Bean
	@ConditionalOnMissingBean
	public DistributedTxAspect distributedTxAspect(TxTemplate txTemplate, TxProperties properties) {
		return new DistributedTxAspect(txTemplate, properties.getDefaultTimeoutSeconds());
	}
}
