package com.mugsun.core.excel;

import cn.idev.excel.ExcelWriter;
import cn.idev.excel.FastExcel;
import cn.idev.excel.annotation.ExcelIgnore;
import cn.idev.excel.annotation.ExcelProperty;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * Excel 导入导出工具（基于 FastExcel）：读上传文件为对象列表、导出对象列表为 xlsx 下载。
 * 字段与列的映射由目标类型的 {@code @ExcelProperty} 声明（含 converter 单列转换）。
 *
 * <p>与 {@code starter-web} 内嵌版（{@code com.mugsun.core.web.excel.ExcelUtil}）的关系：
 * {@link #read(MultipartFile, Class)} 与 {@link #export(HttpServletResponse, String, String, List, Class)}
 * 是原版两个公共方法的<b>同签名平替</b>（含同样的响应头、内容类型、失败文案），合入期调用方只改 import 即可切换；
 * 其余重载（流式写出、{@link ExcelRowHook} 钩子）是叠加能力，不传钩子时行为与原版等价。
 *
 * <p>行钩子语义（见 {@link ExcelRowHook}）：字典译名在调用方组装展示行时完成（本类从不翻译编码）；
 * 列脱敏默认透传上游已裁决的值，钩子的 {@code maskColumn} 只在显式传入钩子时生效；
 * 导入后处理全部在调用方（本类只负责把表格读成行、把行写进表格）。
 */
public class ExcelUtil {

	/** 流式写出的批大小：一批内先过钩子再交 FastExcel，内存里最多同时持有两批行，不整表驻留。 */
	public static final int WRITE_BATCH_SIZE = 500;

	/** 供自动配置注册 Bean（{@link MugsunExcelAutoConfiguration}）；静态调用方式不需要实例。 */
	public ExcelUtil() {
	}

	/**
	 * 读取上传的 Excel 为对象列表（默认首个 sheet、首行表头）。与 starter-web 内嵌版同签名同语义。
	 *
	 * @param file  上传文件
	 * @param clazz 目标类型
	 * @return 解析后的对象列表
	 */
	public static <T> List<T> read(MultipartFile file, Class<T> clazz) {
		try {
			return FastExcel.read(file.getInputStream()).head(clazz).sheet().doReadSync();
		} catch (IOException e) {
			throw new ServiceException("Excel 文件解析失败：" + e.getMessage());
		}
	}

	/**
	 * 从输入流读取对象列表（首个 sheet、首行表头）。流的关闭归调用方——本方法不关流，方便读 classpath 资源/请求体等自有来源。
	 * 解析失败时 FastExcel 的运行时异常原样抛出（与 MultipartFile 版只包装 IO 异常的口径一致）。
	 */
	public static <T> List<T> read(InputStream input, Class<T> clazz) {
		return FastExcel.read(input).head(clazz).sheet().doReadSync();
	}

	/** 同 {@link #read(MultipartFile, Class)}，但每读出一行经钩子 {@link ExcelRowHook#afterImport(Object)} 加工后再返回（导入回译/校验）。 */
	public static <T> List<T> read(MultipartFile file, Class<T> clazz, ExcelRowHook<T> hook) {
		Objects.requireNonNull(hook, "hook");
		List<T> rows = read(file, clazz);
		List<T> mapped = new ArrayList<>(rows.size());
		for (T row : rows) {
			T mappedRow = hook.afterImport(row);
			if (mappedRow == null) {
				throw new IllegalStateException("Excel 导入行钩子 afterImport 返回 null，已拒绝该行");
			}
			mapped.add(mappedRow);
		}
		return mapped;
	}

	/**
	 * 导出对象列表为 xlsx 并写入响应流触发下载。与 starter-web 内嵌版同签名同语义：
	 * 内容类型、UTF-8 文件名头、失败文案（{@code Excel 导出失败：...}）都不变。
	 */
	public static <T> void export(HttpServletResponse response, String fileName, String sheetName, List<T> data, Class<T> clazz) {
		try {
			response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
			response.setCharacterEncoding(StandardCharsets.UTF_8.name());
			String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
			response.setHeader("Content-Disposition", "attachment;filename*=UTF-8''" + encoded + ".xlsx");
			FastExcel.write(response.getOutputStream(), clazz).sheet(sheetName).doWrite(data);
		} catch (IOException e) {
			throw new ServiceException("Excel 导出失败：" + e.getMessage());
		}
	}

	/** 同 {@link #export(HttpServletResponse, String, String, List, Class)}，但逐行走钩子（字典翻译 + 列脱敏），且流式分批写出（见 {@link #write(OutputStream, String, Iterable, Class, ExcelRowHook)}）。 */
	public static <T> void export(HttpServletResponse response, String fileName, String sheetName, List<T> data, Class<T> clazz, ExcelRowHook<T> hook) {
		try {
			response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
			response.setCharacterEncoding(StandardCharsets.UTF_8.name());
			String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
			response.setHeader("Content-Disposition", "attachment;filename*=UTF-8''" + encoded + ".xlsx");
			write(response.getOutputStream(), sheetName, data, clazz, hook);
		} catch (IOException e) {
			throw new ServiceException("Excel 导出失败：" + e.getMessage());
		}
	}

	/**
	 * 流式写出到输出流：按 {@link #WRITE_BATCH_SIZE} 分批交给 FastExcel，{@code data} 可以是惰性 Iterable（边算边写、不整表驻留内存），
	 * 也可以就是普通 List（只是多一层分批，对结果无影响）。FastExcel 写完会关闭 {@link ExcelWriter} 并按其默认关流；
	 * 调用方不要复用本流写第二份数据。
	 */
	public static <T> void write(OutputStream output, String sheetName, Iterable<T> data, Class<T> clazz) {
		write(output, sheetName, data, clazz, null);
	}

	/**
	 * 带钩子的流式写出：每行依次过 {@link ExcelRowHook#beforeExport(Object)}（字典翻译/行组装）、
	 * {@link ExcelRowHook#maskColumn(String, Object)}（列脱敏回写），再进表格。钩子为 {@code null} 时等价于 {@link #write(OutputStream, String, Iterable, Class)}。
	 */
	public static <T> void write(OutputStream output, String sheetName, Iterable<T> data, Class<T> clazz, ExcelRowHook<T> hook) {
		Iterator<T> iterator = data.iterator();
		FastExcel.write(output, clazz).sheet(sheetName).doWrite(() -> nextBatch(iterator, clazz, hook));
	}

	private static <T> Collection<T> nextBatch(Iterator<T> iterator, Class<T> clazz, ExcelRowHook<T> hook) {
		List<T> batch = new ArrayList<>(WRITE_BATCH_SIZE);
		while (batch.size() < WRITE_BATCH_SIZE && iterator.hasNext()) {
			T row = iterator.next();
			if (hook != null) {
				row = hook.beforeExport(row);
				if (row == null) {
					throw new IllegalStateException("Excel 导出行钩子 beforeExport 返回 null，已拒绝写出该行");
				}
				applyMaskColumns(row, clazz, hook);
			}
			batch.add(row);
		}
		return batch;
	}

	/** 对行上每个 @ExcelProperty 字段调用列脱敏钩子并回写（值未变则不动字段）；行模型须为可写字段的 bean。 */
	private static <T> void applyMaskColumns(T row, Class<T> clazz, ExcelRowHook<T> hook) {
		for (Class<?> type = clazz; type != null && type != Object.class; type = type.getSuperclass()) {
			for (Field field : type.getDeclaredFields()) {
				if (Modifier.isStatic(field.getModifiers())
					|| !field.isAnnotationPresent(ExcelProperty.class)
					|| field.isAnnotationPresent(ExcelIgnore.class)) {
					continue;
				}
				try {
					field.setAccessible(true);
					Object value = field.get(row);
					Object masked = hook.maskColumn(field.getName(), value);
					if (!Objects.equals(value, masked)) {
						field.set(row, masked);
					}
				} catch (IllegalAccessException | RuntimeException e) {
					throw new IllegalStateException("列脱敏钩子回写字段失败: "
						+ type.getSimpleName() + "." + field.getName() + "（行模型需为可写字段的 bean）", e);
				}
			}
		}
	}
}
