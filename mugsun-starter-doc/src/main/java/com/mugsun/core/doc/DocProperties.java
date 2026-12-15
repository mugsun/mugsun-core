package com.mugsun.core.doc;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 接口文档配置（前缀 {@code mugsun.doc}）：信息文案、分组与门控都从这里走，不再要求每个应用手写一个配置类。
 * <p>缺省值与原单体保持一致（标题 {@code Mugsun API}、版本 {@code 1.0}），不写任何配置时生成的
 * {@code /v3/api-docs} 内容与原来一致；分组留空时不创建任何 {@code GroupedOpenApi}，文档仍是单一端点。
 */
@ConfigurationProperties(prefix = "mugsun.doc")
public class DocProperties {

	/** 总开关，默认开启；设为 {@code false} 后不注册信息与分组 Bean，且环境后处理器会把 springdoc 本身关掉 */
	private boolean enabled = true;

	/**
	 * 生产（{@code prod} profile）是否允许文档：默认不允许。
	 * 环境后处理器在 prod 下给 {@code springdoc.api-docs.enabled}/{@code swagger-ui.enabled} 补 {@code false}
	 * 默认值（应用显式配置优先）；确需生产开文档时把本项设为 {@code true}，或直接在 YAML 里显式打开 springdoc。
	 */
	private boolean enabledInProd = false;

	/** 文档标题（缺省与原单体一致） */
	private String title = "Mugsun API";

	/** 文档版本（缺省与原单体一致） */
	private String version = "1.0";

	/** 文档描述（缺省与原单体一致） */
	private String description = "Mugsun 平台接口文档（供前端 openapi 类型生成）";

	/** 联系人名称，留空不写 */
	private String contactName;

	/** 联系人链接，留空不写 */
	private String contactUrl;

	/** 联系人邮箱，留空不写 */
	private String contactEmail;

	/** 许可证名称，留空不写 */
	private String licenseName;

	/** 许可证链接，留空不写 */
	private String licenseUrl;

	/**
	 * 分组列表，留空表示不分组（单一 {@code /v3/api-docs}）；写了才按组创建 {@code GroupedOpenApi}，
	 * 每组生成 {@code /v3/api-docs/<分组名>}。通过 {@code mugsun.doc.groups[0].name} 等方式配置。
	 */
	private List<Group> groups = new ArrayList<>();

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isEnabledInProd() {
		return enabledInProd;
	}

	public void setEnabledInProd(boolean enabledInProd) {
		this.enabledInProd = enabledInProd;
	}

	public String getTitle() {
		return title;
	}

	public void setTitle(String title) {
		this.title = title;
	}

	public String getVersion() {
		return version;
	}

	public void setVersion(String version) {
		this.version = version;
	}

	public String getDescription() {
		return description;
	}

	public void setDescription(String description) {
		this.description = description;
	}

	public String getContactName() {
		return contactName;
	}

	public void setContactName(String contactName) {
		this.contactName = contactName;
	}

	public String getContactUrl() {
		return contactUrl;
	}

	public void setContactUrl(String contactUrl) {
		this.contactUrl = contactUrl;
	}

	public String getContactEmail() {
		return contactEmail;
	}

	public void setContactEmail(String contactEmail) {
		this.contactEmail = contactEmail;
	}

	public String getLicenseName() {
		return licenseName;
	}

	public void setLicenseName(String licenseName) {
		this.licenseName = licenseName;
	}

	public String getLicenseUrl() {
		return licenseUrl;
	}

	public void setLicenseUrl(String licenseUrl) {
		this.licenseUrl = licenseUrl;
	}

	public List<Group> getGroups() {
		return groups;
	}

	public void setGroups(List<Group> groups) {
		this.groups = groups == null ? new ArrayList<>() : new ArrayList<>(groups);
	}

	/** 一组文档：名字决定其端点后缀，路径与包范围至少写一个 */
	public static class Group {

		/** 分组名，如 {@code system} → {@code /v3/api-docs/system} */
		private String name;

		/** 路径匹配（如 {@code /system/**}），可写多个 */
		private List<String> pathsToMatch = new ArrayList<>();

		/** 扫描的包（如 {@code com.mugsun.boot.system}），可写多个 */
		private List<String> packagesToScan = new ArrayList<>();

		public String getName() {
			return name;
		}

		public void setName(String name) {
			this.name = name;
		}

		public List<String> getPathsToMatch() {
			return pathsToMatch;
		}

		public void setPathsToMatch(List<String> pathsToMatch) {
			this.pathsToMatch = pathsToMatch == null ? new ArrayList<>() : new ArrayList<>(pathsToMatch);
		}

		public List<String> getPackagesToScan() {
			return packagesToScan;
		}

		public void setPackagesToScan(List<String> packagesToScan) {
			this.packagesToScan = packagesToScan == null ? new ArrayList<>() : new ArrayList<>(packagesToScan);
		}
	}
}
