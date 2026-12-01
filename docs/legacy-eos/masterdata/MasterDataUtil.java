package com.sgtz.icpro.plan.masterdata;

import java.text.SimpleDateFormat;
import java.util.Date;

import com.eos.foundation.eoscommon.BusinessDictUtil;

/**
 * 主数据接收接口公共工具。
 *
 * <p>只放与业务无关的取值、格式转换方法，保持 Service 里只处理映射。</p>
 */
public final class MasterDataUtil {

	/** 命名 SQL 命名空间：目录路径 + 文件名，对应 masterdata.namingsqlx */
	public static final String NS = "com.sgtz.icpro.plan.masterdata.masterdata.";

	/** 租户：与现网 ORG_ORGANIZATION.TENANT_ID 保持一致；字典 MASTERDATA_TENANT_ID 可覆盖 */
	private static final String DICT_TYPE = "MASTERDATA_TENANT_ID";
	private static final String DICT_KEY = "TENANT_ID";
	private static final String DEFAULT_TENANT = "default";

	private MasterDataUtil() {
	}

	public static boolean isBlank(String s) {
		return s == null || s.trim().length() == 0;
	}

	public static String trim(String s) {
		return s == null ? null : s.trim();
	}

	public static String trimToEmpty(String s) {
		return s == null ? "" : s.trim();
	}

	/** 主数据状态 → 本地状态码：E 正常→01，F 停用→02（COF_ORGSTATUS） */
	public static String statusCode(String dataStatus) {
		return "F".equals(dataStatus) ? "02" : "01";
	}

	/** 本地状态码 → 描述 */
	public static String statusDescOf(String statusCode) {
		return "02".equals(statusCode) ? "注销" : "正常";
	}

	/** 数据状态标识 → 描述：E 正常 / F 停用（员工 DATACODE 用） */
	public static String dataStatusDesc(String dataStatus) {
		return "F".equals(dataStatus) ? "停用" : "正常";
	}

	/** 是否虚拟单位 → 本地码：Y→01 是，N→02 否 */
	public static String yesNoCode(String v) {
		return "Y".equals(v) ? "01" : "02";
	}

	/** 本地码 → 是否描述 */
	public static String yesNoDescOf(String code) {
		return "01".equals(code) ? "是" : "否";
	}

	/** 主数据单位性质 → 平台 ORGTYPE（COF_ORGTYPE） */
	public static String platformOrgType(String orgType) {
		if ("4".equals(orgType)) {
			return "department";
		}
		if ("41".equals(orgType)) {
			return "virtual_org";
		}
		return "company";
	}

	/** 主数据单位性质 → ORGZTYPE 编码 */
	public static String orgzTypeCode(String orgType) {
		if ("4".equals(orgType)) {
			return "02";
		}
		if ("41".equals(orgType)) {
			return "03";
		}
		return "01";
	}

	/**
	 * 主数据单位性质 → ORGZDESC 描述。
	 * 业务 SQL 按 ORGZDESC in ('部门','科室','车间','班组') 识别部门类机构，
	 * 所以这里不能直接落主数据的“企业/事业单位”原文。
	 */
	public static String orgzDesc(String orgType) {
		if ("4".equals(orgType)) {
			return "部门";
		}
		if ("41".equals(orgType)) {
			return "其他";
		}
		if ("1".equals(orgType)) {
			return "事业单位";
		}
		return "法人单位";
	}

	/** 主数据人员状态 → STATUSCODE：1在职 01，2离职 02，3退休 03，4返聘 04 */
	public static String empStatusCode(String employeeStatus) {
		if ("2".equals(employeeStatus)) {
			return "02";
		}
		if ("3".equals(employeeStatus)) {
			return "03";
		}
		if ("4".equals(employeeStatus)) {
			return "04";
		}
		return "01";
	}

	/** 主数据人员状态 → EMPSTATUS（COF_EMPSTATUS）：on 在岗 / leave 离职 / off 退休 */
	public static String empStatusValue(String employeeStatus) {
		if ("2".equals(employeeStatus)) {
			return "leave";
		}
		if ("3".equals(employeeStatus)) {
			return "off";
		}
		return "on";
	}

	/** 租户取字典，字典缺失时用默认值（BusinessDictUtil 找不到会抛异常） */
	public static String tenantId() {
		try {
			String v = BusinessDictUtil.getDictName(DICT_TYPE, DICT_KEY);
			return isBlank(v) ? DEFAULT_TENANT : v.trim();
		} catch (Throwable t) {
			return DEFAULT_TENANT;
		}
	}

	/** 报文外层 timestamp（毫秒）转 Date，缺失时取当前时间 */
	public static Date pushTime(Object timestamp) {
		if (timestamp instanceof Number) {
			long v = ((Number) timestamp).longValue();
			if (v > 0L) {
				return new Date(v);
			}
		}
		return new Date();
	}

	/** 按 orgPath 计算层级：1000/1001→2，空值按 1 级 */
	public static int levelOf(String orgPath) {
		if (isBlank(orgPath)) {
			return 1;
		}
		int level = 1;
		for (int i = 0; i < orgPath.length(); i++) {
			if (orgPath.charAt(i) == '/') {
				level++;
			}
		}
		return level;
	}

	/**
	 * 日期统一成 yyyy-MM-dd 交给 SQL 里的 TO_DATE；空值或非法值返回 null。
	 * 主数据约定传 YYYY-MM-DD，这里顺带兼容带时分秒的写法。
	 */
	public static String dateString(String v) {
		if (isBlank(v)) {
			return null;
		}
		String s = v.trim();
		if (s.length() > 10) {
			s = s.substring(0, 10);
		}
		try {
			SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd");
			fmt.setLenient(false);
			fmt.parse(s);
			return s;
		} catch (Exception e) {
			return null;
		}
	}
}
