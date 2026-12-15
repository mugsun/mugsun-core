package com.mugsun.core.excel;

/**
 * Excel 导入/导出的逐行钩子：把过去由调用方在「提交给 {@link ExcelUtil} 之前」手工做的行组装收敛成一个明确的扩展点，
 * 语义与既有用法一致、且默认全部透传，不传钩子时行为与旧版 {@code ExcelUtil} 逐字等价。
 *
 * <p>三个时机分工（与现网调用方的真实做法一一对应）：
 * <ul>
 *   <li>{@link #beforeExport(Object)} —— <b>字典翻译 / 行组装钩子</b>。导出行通常是展示模型
 *       （如部门名、角色名串、状态文案），调用方在这里把实体译成展示行：编码译名、拼串、补默认值都归它管，
 *       {@code ExcelUtil} 只负责把返回的行写进表格，不做任何翻译。建议返回新行对象而不是原地改传入行，
 *       源行还要留着做别的用途时尤其如此。</li>
 *   <li>{@link #maskColumn(String, Object)} —— <b>列脱敏钩子</b>。写出前对每个 {@code @ExcelProperty} 字段调用一次，
 *       返回这个字段的最终值（原样返回 = 不处理）。现网脱敏主要发生在更上游（字段级权限裁决已给出明文/脱敏/不可见的形态值，
 *       导出行拿到的就是裁决后的值、透传即可），本钩子是 Excel 层最后一个改写点，用于「只有导出场景才需要打码」的列。
 *       返回值会被回写到行对象对应字段，所以行模型必须是可写字段的普通 bean（record/不可变模型不适用本钩子）。</li>
 *   <li>{@link #afterImport(Object)} —— <b>导入回译钩子</b>。读出行后逐行调用：模板里填的是展示名时在这里译回编码/校验行格式，
 *       与 {@code beforeExport} 对称，不合格行抛业务异常拒绝整批即可（调用方决定是整批失败还是逐行收集）。</li>
 * </ul>
 *
 * <p>实现尽量做成无状态单例；钩子抛出的 {@link RuntimeException} 原样向上抛（导出的包装为 {@code ServiceException}
 * 只发生在 IO 失败时），不要在钩子里吞异常后返回半成品行。
 *
 * @param <T> 行模型类型（导入/导出共用同一模型类时两边同型；导出展示模型与导入模型不同型时，导出重载用展示模型的类型参数）
 */
public interface ExcelRowHook<T> {

	/** 导出行钩子：入参是业务行，返回要真正写入表格的行。默认透传。返回 {@code null} 会被 {@link ExcelUtil} 拒绝（整批失败）。 */
	default T beforeExport(T row) {
		return row;
	}

	/** 导入行钩子：入参是刚从表格读出的行，返回业务侧继续加工后的行。默认透传。返回 {@code null} 会被 {@link ExcelUtil} 拒绝（整批失败）。 */
	default T afterImport(T row) {
		return row;
	}

	/**
	 * 列脱敏钩子：对行上每个 {@code @ExcelProperty} 字段（{@code @ExcelIgnore} 除外），
	 * 在 {@link #beforeExport(Object)} 之后、写出之前调用。{@code fieldName} 是 Java 字段名（不是表格列头），
	 * 按字段名分派列规则；返回值必须是该字段可接受的类型，写不回去（字段不可写）时整批失败。
	 * 默认原样返回。
	 */
	default Object maskColumn(String fieldName, Object value) {
		return value;
	}
}
