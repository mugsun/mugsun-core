package com.mugsun.core.datasource;

/**
 * 写后即读主库粘滞窗口的主体快照：由租户标识与操作人标识共同确定粘滞隔离边界。
 *
 * @param tenantId 租户标识（可为空，空时按配置的默认租户标识归并）
 * @param actorId  操作人标识（如用户主键或登录账号，为空时不启用粘滞）
 */
public record WriteStickyActor(String tenantId, String actorId) {
}
