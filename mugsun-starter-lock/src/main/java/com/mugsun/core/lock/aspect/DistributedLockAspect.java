package com.mugsun.core.lock.aspect;

import com.mugsun.core.lock.annotation.DistributedLock;
import com.mugsun.core.lock.annotation.LockFailAction;
import com.mugsun.core.lock.exception.LockFailedException;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.Ordered;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.BeanResolver;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.util.ObjectUtils;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;

/**
 * 让 {@link DistributedLock} 生效：只允许同步方法，退出时默认等外层事务完成后释放。
 *
 * <p>顺序为 {@link #ORDER}，位于读写分离、分布式事务和默认的 {@code @Transactional} 拦截器之外。
 * 同一次代理调用先拿锁，再开事务，提交或回滚完成后才释放锁。需要先执行的切面应使用更小的顺序值。
 */
@Aspect
@Order(DistributedLockAspect.ORDER)
public class DistributedLockAspect {

	/** 切面顺序：数字越小越靠外 */
	public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 50;

	private static final Logger log = LoggerFactory.getLogger(DistributedLockAspect.class);

	private final LockTemplate lockTemplate;

	private final BeanResolver beanResolver;

	private final ExpressionParser parser = new SpelExpressionParser();

	private final ParameterNameDiscoverer parameterNames = new DefaultParameterNameDiscoverer();

	private final Map<String, Expression> expressions = new ConcurrentHashMap<>();

	public DistributedLockAspect(LockTemplate lockTemplate) {
		this(lockTemplate, null);
	}

	/**
	 * 创建分布式锁切面。
	 *
	 * @param lockTemplate 分布式锁模板
	 * @param beanResolver 让 key 表达式里能写 {@code @someBean.method()}；传 null 就不支持这种写法
	 */
	public DistributedLockAspect(LockTemplate lockTemplate, BeanResolver beanResolver) {
		this.lockTemplate = lockTemplate;
		this.beanResolver = beanResolver;
	}

	@Around(value = "@annotation(lock)", argNames = "joinPoint,lock")
	public Object around(ProceedingJoinPoint joinPoint, DistributedLock lock) throws Throwable {
		Method method = targetMethod(joinPoint);
		boolean skipOnFail = lock.onFail() == LockFailAction.SKIP;
		Class<?> returnType = method.getReturnType();
		if (isAsync(returnType)) {
			throw unsupportedReturnType(method);
		}
		if (skipOnFail && returnType.isPrimitive() && returnType != void.class) {
			// 每次调用都报，不等到真的抢不到锁那一次才暴露
			throw new IllegalStateException(method + " 的返回值是基本类型 " + returnType
				+ "，没抢到锁时没有空值可以返回，不能用 onFail = SKIP；把返回值改成 void 或包装类型");
		}
		String key = lockKey(joinPoint, method, lock);
		Duration waitTime = lock.waitTime() > 0 ? Duration.of(lock.waitTime(), lock.timeUnit().toChronoUnit())
			: LockTemplate.NO_WAIT;
		Duration leaseTime = lock.leaseTime() > 0 ? Duration.of(lock.leaseTime(), lock.timeUnit().toChronoUnit())
			: null;
		Optional<LockHandle> handle = lockTemplate.tryLock(key, waitTime, leaseTime);
		if (handle.isEmpty()) {
			if (skipOnFail) {
				log.debug("没抢到锁 {}，跳过 {}", key, method);
				return null;
			}
			throw new LockFailedException(key,
				lock.message().isEmpty() ? LockTemplate.DEFAULT_FAIL_MESSAGE : lock.message());
		}
		LockHandle acquired = handle.get();
		if (!acquired.isHeld()) {
			acquired.close();
			if (skipOnFail) {
				log.debug("锁 {} 在进入方法前已失效，跳过 {}", key, method);
				return null;
			}
			throw new LockFailedException(key,
				lock.message().isEmpty() ? LockTemplate.DEFAULT_FAIL_MESSAGE : lock.message());
		}
		try {
			Object result = joinPoint.proceed();
			if (result != null && isAsync(result.getClass())) {
				throw unsupportedReturnType(method);
			}
			return result;
		} finally {
			if (lock.releaseAfterTransaction() && lockTemplate.isTransactionActive()) {
				lockTemplate.releaseAfterTransaction(acquired);
			} else {
				acquired.close();
			}
		}
	}

	private static IllegalStateException unsupportedReturnType(Method method) {
		return new IllegalStateException("@DistributedLock 仅支持同步方法，不能返回 CompletionStage、Future 或 Publisher: "
			+ method);
	}

	private static boolean isAsync(Class<?> type) {
		return CompletionStage.class.isAssignableFrom(type) || Future.class.isAssignableFrom(type) || isPublisher(type);
	}

	// 按名称遍历完整继承层次，不要求应用引入 Reactive Streams。
	private static boolean isPublisher(Class<?> type) {
		for (Class<?> current = type; current != null; current = current.getSuperclass()) {
			if ("org.reactivestreams.Publisher".equals(current.getName())) {
				return true;
			}
			for (Class<?> contract : current.getInterfaces()) {
				if (isPublisher(contract)) {
					return true;
				}
			}
		}
		return false;
	}

	private String lockKey(ProceedingJoinPoint joinPoint, Method method, DistributedLock lock) {
		String name = lock.name().isEmpty() ? method.getDeclaringClass().getName() + "." + method.getName()
			: lock.name();
		if (lock.key().isEmpty()) {
			return name;
		}
		Object[] args = joinPoint.getArgs();
		MethodBasedEvaluationContext context = new MethodBasedEvaluationContext(
			new LockExpressionRoot(method, args, joinPoint.getTarget()), method, args, parameterNames);
		if (beanResolver != null) {
			context.setBeanResolver(beanResolver);
		}
		Object value = expressions.computeIfAbsent(lock.key(), parser::parseExpression).getValue(context);
		if (value == null) {
			// 参数名写错时 SpEL 不报错、直接算出空；不拦的话所有调用会悄悄共用一把锁
			throw new IllegalStateException("@DistributedLock 的 key 表达式 \"" + lock.key() + "\" 在 " + method
				+ " 上算出来是空：检查表达式里的参数名有没有写错、传进来的值是不是空");
		}
		return name + ":" + ObjectUtils.nullSafeToString(value);
	}

	private static Method targetMethod(ProceedingJoinPoint joinPoint) {
		Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
		Object target = joinPoint.getTarget();
		if (target == null) {
			return method;
		}
		// 换成实现类上的方法：接口代理时签名里是接口方法，拿不到实现类的参数名
		return AopUtils.getMostSpecificMethod(method, AopProxyUtils.ultimateTargetClass(target));
	}
}
