package com.mugsun.core.web.jackson;

/**
 * Mugsun 全局响应视图层级定义。
 * <p>四级继承链：{@link Summary} → {@link Detail} → {@link Admin} → {@link SuperAdmin}。
 * 高级视图自动包含所有低级视图的字段；未标注 {@link MugsunView} / {@code @JsonView} 的字段因
 * {@code DEFAULT_VIEW_INCLUSION=true} 在所有视图下始终输出。
 */
public final class Views {

	private Views() {
	}

	/** 摘要视图 — 列表、下拉、公开摘要 */
	public interface Summary {
	}

	/** 详情视图 — 详情页、个人中心 */
	public interface Detail extends Summary {
	}

	/** 管理视图 — 租户/普通管理员 */
	public interface Admin extends Detail {
	}

	/** 超管视图 — 平台超级管理员 */
	public interface SuperAdmin extends Admin {
	}
}
