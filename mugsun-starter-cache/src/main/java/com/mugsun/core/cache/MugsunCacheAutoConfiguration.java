package com.mugsun.core.cache;

import com.alicp.jetcache.support.Fastjson2ValueDecoder;
import com.alicp.jetcache.support.Fastjson2ValueEncoder;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * JetCache 缓存自动配置：注册 Fastjson2 的 value 编解码 Bean，并把本 starter 的配置绑上 {@link MugsunCacheProperties}。
 *
 * <p>为什么不用 JetCache 内置的 {@code Fastjson2ValueEncoder.INSTANCE}：它的实例在数据前写 4 字节编码器编号，
 * 读取时按编号查 DecoderMap，而 JetCache 2.7.9 默认表只登记了 java / kryo、没有 Fastjson2——
 * 远程缓存写得进读不出（no decoder for identity number），多机失效广播也解不开，而且只打日志不抛错。
 * 这里注册不带编号的实例（构造参数 {@code false}）：读写固定走 Fastjson2 JSON，也不会被带 java 编号的脏数据引到 JDK 反序列化。
 * 代价是无法读回用 {@code INSTANCE} 写过的旧数据——那批数据本来也读不回，属预期内的一次性失效。
 *
 * <p>推荐的 yml（上游键由 JetCache 自动配置消费，本类不绑定）：
 * <pre>{@code
 * jetcache:
 *   statIntervalMinutes: 1
 *   areaInCacheName: false
 *   local:
 *     default:
 *       type: linkedhashmap
 *       limit: 500
 *       expireAfterWriteInMillis: 3600000
 *   remote:
 *     default:
 *       type: redis.lettuce
 *       valueEncoder: bean:jsonValueEncoder
 *       valueDecoder: bean:jsonValueDecoder
 *       broadcastChannel: mugsun   # 多机失效广播频道；留空 JetCache 2.7.9 会静默不装 BroadcastManager
 *       # uri 不要在这里手拼口令：由 JetCacheRedisUriEnvironmentPostProcessor 按 spring.data.redis 合成并核对
 * }</pre>
 *
 * <p>关闭方式：{@code mugsun.cache.enabled=false}（同时让两个环境后处理器跳过）；只改编解码器选型时
 * 自行声明同名 Bean {@code jsonValueEncoder}/{@code jsonValueDecoder}，本配置按名退让（{@code @ConditionalOnMissingBean(name=...)}）。
 * 注意 {@code keyConvertor: bean:tenantKeyConvertor} 这类租户键转换属于产品配置，不在本 starter 里注册，留在应用侧 yml + Bean。
 */
@AutoConfiguration
@ConditionalOnClass(Fastjson2ValueEncoder.class)
@ConditionalOnProperty(prefix = "mugsun.cache", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(MugsunCacheProperties.class)
public class MugsunCacheAutoConfiguration {

	@Bean(name = "jsonValueEncoder")
	@ConditionalOnMissingBean(name = "jsonValueEncoder")
	public Fastjson2ValueEncoder jsonValueEncoder() {
		return new Fastjson2ValueEncoder(false);
	}

	@Bean(name = "jsonValueDecoder")
	@ConditionalOnMissingBean(name = "jsonValueDecoder")
	public Fastjson2ValueDecoder jsonValueDecoder() {
		return new Fastjson2ValueDecoder(false);
	}
}
