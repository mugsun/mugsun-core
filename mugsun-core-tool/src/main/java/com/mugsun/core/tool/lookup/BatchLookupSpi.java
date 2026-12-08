package com.mugsun.core.tool.lookup;

import java.util.Collection;
import java.util.Map;

/**
 * 批量键值查询扩展点：用于字典、用户、部门、租户、枚举等关联名称的一次性批量回显，避免 N+1 查询或远程调用。
 *
 * @param <K> 键类型（如主键 ID 或字典编码）
 * @param <V> 回显值类型（如名称或摘要对象）
 */
public interface BatchLookupSpi<K, V> {

	/** 扩展点类型标识（如 {@code "dict"}、{@code "user"}、{@code "dept"}） */
	String type();

	/** 批量查询键对应的结果映射，不存在的键可省略，永远返回非 null Map */
	Map<K, V> lookup(Collection<K> keys);
}
