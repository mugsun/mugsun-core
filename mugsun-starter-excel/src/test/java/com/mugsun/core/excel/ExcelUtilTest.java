package com.mugsun.core.excel;

import cn.idev.excel.annotation.ExcelProperty;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 写读往返冒烟 + 钩子语义（字典翻译/列脱敏/导入回译）断言。 */
class ExcelUtilTest {

	/** 部门存编码（字典 code）、状态存编码——展示名靠钩子翻译，与现网「调用方组装展示行」的语义一致。 */
	public static class Row {
		@ExcelProperty("用户名")
		private String username;
		@ExcelProperty("手机")
		private String phone;
		@ExcelProperty("部门")
		private String dept;
		@ExcelProperty("状态(1启用/0禁用)")
		private Integer status;

		public Row() {
		}

		public Row(String username, String phone, String dept, Integer status) {
			this.username = username;
			this.phone = phone;
			this.dept = dept;
			this.status = status;
		}

		public String getUsername() {
			return username;
		}

		public void setUsername(String username) {
			this.username = username;
		}

		public String getPhone() {
			return phone;
		}

		public void setPhone(String phone) {
			this.phone = phone;
		}

		public String getDept() {
			return dept;
		}

		public void setDept(String dept) {
			this.dept = dept;
		}

		public Integer getStatus() {
			return status;
		}

		public void setStatus(Integer status) {
			this.status = status;
		}
	}

	private static List<Row> sampleRows() {
		return List.of(
			new Row("zhangsan", "13800000000", "RD001", 1),
			new Row("lisi", "13911112222", "RD002", 0));
	}

	@Test
	void streamWriteThenReadRoundTrips() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ExcelUtil.write(out, "用户", sampleRows(), Row.class);

		List<Row> back = ExcelUtil.read(new ByteArrayInputStream(out.toByteArray()), Row.class);

		assertThat(back).hasSize(2);
		assertThat(back.get(0).getUsername()).isEqualTo("zhangsan");
		assertThat(back.get(0).getPhone()).isEqualTo("13800000000");
		assertThat(back.get(0).getDept()).isEqualTo("RD001");
		assertThat(back.get(0).getStatus()).isEqualTo(1);
		assertThat(back.get(1).getUsername()).isEqualTo("lisi");
		assertThat(back.get(1).getStatus()).isEqualTo(0);
	}

	@Test
	void multipartReadRoundTrips() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ExcelUtil.write(out, "用户", sampleRows(), Row.class);
		MockMultipartFile file = new MockMultipartFile("file", "users.xlsx",
			"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", out.toByteArray());

		List<Row> back = ExcelUtil.read(file, Row.class);

		assertThat(back).hasSize(2);
		assertThat(back.get(1).getUsername()).isEqualTo("lisi");
	}

	@Test
	void legacyHttpExportSetsHeadersAndBodyReadable() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		ExcelUtil.export(response, "用户数据", "用户", sampleRows(), Row.class);

		assertThat(response.getContentType())
			.contains("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
		assertThat(response.getHeader("Content-Disposition")).contains("filename*=UTF-8''");
		List<Row> back = ExcelUtil.read(
			new ByteArrayInputStream(response.getContentAsByteArray()), Row.class);
		assertThat(back).hasSize(2);
		assertThat(back.get(0).getUsername()).isEqualTo("zhangsan");
	}

	@Test
	void emptyDataWritesHeaderOnly() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ExcelUtil.write(out, "用户", List.of(), Row.class);
		List<Row> back = ExcelUtil.read(new ByteArrayInputStream(out.toByteArray()), Row.class);
		assertThat(back).isEmpty();
	}

	@Test
	void hooksTranslateDictAndMaskColumnWithoutMutatingSourceRow() throws Exception {
		Row source = new Row("zhangsan", "13800000000", "RD001", 1);
		ExcelRowHook<Row> hook = new ExcelRowHook<>() {
			@Override
			public Row beforeExport(Row row) {
				// 字典翻译：编码 → 展示名；返回副本，源行不动
				Row copy = new Row(row.getUsername(), row.getPhone(), row.getDept(), row.getStatus());
				copy.setDept("RD001".equals(row.getDept()) ? "研发中心" : row.getDept());
				return copy;
			}

			@Override
			public Object maskColumn(String fieldName, Object value) {
				if ("phone".equals(fieldName) && value instanceof String phone && phone.length() == 11) {
					return phone.substring(0, 3) + "****" + phone.substring(7);
				}
				return value;
			}
		};

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ExcelUtil.write(out, "用户", List.of(source), Row.class, hook);
		List<Row> back = ExcelUtil.read(new ByteArrayInputStream(out.toByteArray()), Row.class);

		assertThat(back).hasSize(1);
		assertThat(back.get(0).getDept()).isEqualTo("研发中心");
		assertThat(back.get(0).getPhone()).isEqualTo("138****0000");
		// 源行不被钩子污染
		assertThat(source.getDept()).isEqualTo("RD001");
		assertThat(source.getPhone()).isEqualTo("13800000000");
	}

	@Test
	void afterImportHookTranslatesBack() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ExcelUtil.write(out, "用户", List.of(new Row("zhangsan", "13800000000", "研发中心", 1)), Row.class);
		MockMultipartFile file = new MockMultipartFile("file", "users.xlsx", null, out.toByteArray());

		List<Row> back = ExcelUtil.read(file, Row.class, new ExcelRowHook<>() {
			@Override
			public Row afterImport(Row row) {
				if ("研发中心".equals(row.getDept())) {
					row.setDept("RD001");
				}
				return row;
			}
		});

		assertThat(back).hasSize(1);
		assertThat(back.get(0).getDept()).isEqualTo("RD001");
	}
}
