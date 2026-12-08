package com.mugsun.core.mq.broadcast;

import java.util.function.Consumer;

/**
 * 集群广播通道：用于权限变更、租户配置刷新、限流规则热更新、本地缓存失效等需要集群所有实例同时感知的场景。
 */
public interface MqBroadcaster {

	/** 向指定频道发布广播消息（所有订阅节点都会收到） */
	void publish(String channel, String payload);

	/** 订阅指定频道的广播消息 */
	void subscribe(String channel, Consumer<String> listener);
}
