package org.example.external;

import com.mugsun.core.datasource.ReadOnly;
import com.mybatisflex.core.datasource.DataSourceKey;

/** 验证非 com.mugsun 业务包同样能被 @ReadOnly 切面代理路由。 */
public class ExternalReadService {

	@ReadOnly
	public String currentKey() {
		return DataSourceKey.get();
	}
}
