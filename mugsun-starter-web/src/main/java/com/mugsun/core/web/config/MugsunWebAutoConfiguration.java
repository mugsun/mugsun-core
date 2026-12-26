package com.mugsun.core.web.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import com.mugsun.core.web.crypto.ApiCryptoService;
import com.mugsun.core.web.crypto.DecryptRequestAdvice;
import com.mugsun.core.web.crypto.EncryptResponseAdvice;
import com.mugsun.core.web.handler.ErrorLogListener;
import com.mugsun.core.web.handler.GlobalExceptionHandler;
import com.mugsun.core.web.jackson.Jackson3ContractCustomizer;
import com.mugsun.core.web.jackson.MugsunJacksonProperties;
import com.mugsun.core.web.jackson.MugsunRoleSupplier;
import com.mugsun.core.web.jackson.MugsunViewCustomizer;
import com.mugsun.core.web.jackson.MugsunViewResolver;
import com.mugsun.core.web.jackson.MugsunViewResponseAdvice;
import com.mugsun.core.web.jackson.SafeNumberModule;
import com.mugsun.core.web.jackson.SerializationPipelineVerifier;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web 基座自动装配：注册全局异常处理、Jackson 3 大整数序列化与契约定制、{@code @MugsunView} 视图过滤、
 * 序列化管线启动校验、Sa-Token 注解鉴权拦截器与接口加解密 Advice。
 */
@AutoConfiguration
@EnableConfigurationProperties(MugsunJacksonProperties.class)
public class MugsunWebAutoConfiguration implements WebMvcConfigurer {

	@Bean
	@ConditionalOnMissingBean
	public GlobalExceptionHandler globalExceptionHandler(ObjectProvider<ErrorLogListener> errorLogListeners) {
		return new GlobalExceptionHandler(errorLogListeners);
	}

	@Bean
	@ConditionalOnMissingBean
	public SafeNumberModule safeNumberModule() {
		return new SafeNumberModule();
	}

	@Bean
	@ConditionalOnMissingBean
	public Jackson3ContractCustomizer jackson3ContractCustomizer() {
		return new Jackson3ContractCustomizer();
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "mugsun.jackson", name = "pipeline-check", havingValue = "true", matchIfMissing = true)
	public SerializationPipelineVerifier serializationPipelineVerifier(ApplicationContext applicationContext) {
		return new SerializationPipelineVerifier(applicationContext);
	}

	@Bean
	@ConditionalOnMissingBean
	public MugsunViewResolver mugsunViewResolver(MugsunJacksonProperties properties,
			ObjectProvider<MugsunViewCustomizer> customizers) {
		MugsunViewResolver resolver = new MugsunViewResolver(properties.getView());
		customizers.orderedStream().forEach(customizer -> customizer.customize(resolver));
		return resolver;
	}

	@Bean
	@ConditionalOnMissingBean
	public MugsunViewResponseAdvice mugsunViewResponseAdvice(MugsunViewResolver viewResolver,
			ObjectProvider<MugsunRoleSupplier> roleSupplier) {
		return new MugsunViewResponseAdvice(viewResolver, roleSupplier.getIfAvailable());
	}

	@Bean
	@ConditionalOnMissingBean
	public ApiCryptoService apiCryptoService() {
		return new ApiCryptoService();
	}

	@Bean
	@ConditionalOnMissingBean
	public DecryptRequestAdvice decryptRequestAdvice(ApiCryptoService apiCryptoService, JsonMapper jsonMapper) {
		return new DecryptRequestAdvice(apiCryptoService, jsonMapper);
	}

	@Bean
	@ConditionalOnMissingBean
	public EncryptResponseAdvice encryptResponseAdvice(ApiCryptoService apiCryptoService, JsonMapper jsonMapper) {
		return new EncryptResponseAdvice(apiCryptoService, jsonMapper);
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		// SSE/DeferredResult 完成后 Tomcat ASYNC 回派时无 Sa-Token 请求上下文，跳过以免打断已提交的流
		SaInterceptor sa = new SaInterceptor();
		registry.addInterceptor(new HandlerInterceptor() {
			@Override
			public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
				throws Exception {
				if (request.getDispatcherType() == DispatcherType.ASYNC) {
					return true;
				}
				return sa.preHandle(request, response, handler);
			}
		}).addPathPatterns("/**");
	}
}
