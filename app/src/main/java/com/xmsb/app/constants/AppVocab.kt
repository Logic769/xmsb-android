package com.xmsb.app.constants

/**
 * 大类 id ↔ 中文名（与 insight-web/src/constants/categories.ts 和后端 vocab 保持一致）。
 * 与 IT之家样式无关，是业务枚举。
 */
object Categories {
    val ORDER: List<String> = listOf(
        "project_application",
        "industry_policy",
        "talent_application",
        "enterprise_certification",
        "funding_subsidy",
        "other",
    )

    private val NAMES: Map<String, String> = mapOf(
        "project_application" to "项目申报",
        "industry_policy" to "行业政策",
        "talent_application" to "人才申报",
        "enterprise_certification" to "企业资质申报",
        "funding_subsidy" to "资金补贴",
        "other" to "其他",
    )

    /** 未知 id 原样返回；空 id 返回空串，由调用方决定是否显示。 */
    fun name(id: String?): String {
        val key = id?.trim().orEmpty()
        if (key.isEmpty()) return ""
        return NAMES[key] ?: key
    }
}

/**
 * 爬虫 source id → 中文发布单位名（照 insight-web/src/constants/sources.ts 移植，未知原样显示）。
 */
object SourceNames {
    private val NAMES: Map<String, String> = mapOf(
        "prov-sci-tech" to "省科技厅",
        "city-sme" to "市中小企业服务局",
        "pboc-news" to "中国人民银行",
        "tech-daily" to "科技日报",
        "most_kjjh" to "科技部（国家科技管理信息系统）",
        "ndrc_tz" to "国家发展改革委",
        "ctp_kjb" to "长春高新区",
        "gov_qiye" to "中国政府网（惠企政策）",
        "rc_jxzzb" to "江西省委组织部（人才政策）",
        "shpolicy_ssme" to "上海企业服务云",
        "most_sbtz" to "科技部（国家科技管理信息系统）",
        "most_fuwu_tztg" to "科技部政务服务平台",
        "nsfc_tzgg11" to "国家自然科学基金委员会",
        "stcsm_xmsb" to "上海市科学技术委员会",
        "hubei_kjt_tzgg" to "湖北省科学技术厅",
        "shandong_kjt_tzgg" to "山东省科学技术厅",
        "hunan_kjt_xmsb" to "湖南省科学技术厅",
        "anhui_kjt_tzgg" to "安徽省科学技术厅",
        "fujian_kjt_xmgl" to "福建省科学技术厅",
        "shaanxi_kjt_tzgg" to "陕西省科学技术厅",
        "hainan_kjt_tzgg" to "海南省科学技术厅",
        "kjj_cq_tzgg" to "重庆市科学技术局",
        "kxjs_tj_xmsb" to "天津市科学技术局",
        "hebei_kjt_tzgg" to "河北省科学技术厅",
        "bua_kjc_xmsb" to "北京农学院科学技术处",
        "xauat_gjbwxm" to "西安建筑科技大学科学技术研究院",
        "nckjj_tztg" to "南昌市科技创新局",
        "zhejiang_kjt_zcfg" to "浙江省科学技术厅",
        "jiangxi_kjt_tzgg" to "江西省科学技术厅",
        "gov_zhengce" to "中国政府网（政策文件库）",
        "ndrc_tzgg" to "国家发展改革委",
        "miit_zcwjk" to "工业和信息化部（政策文件库）",
        "mofcom_zcfb" to "商务部",
        "mee_zcwj" to "生态环境部",
        "mohrss_zcfg" to "人力资源和社会保障部（政策法规）",
        "moe_zywj" to "教育部",
        "moa_tzgg_bl" to "农业农村部（部令）",
        "moa_tzgg_gg" to "农业农村部（公告）",
        "moa_tzgg_tz" to "农业农村部（通知）",
        "moa_tzgg_tfw" to "农业农村部（其他）",
        "chinatax_zcfg" to "国家税务总局（政策文件）",
        "cnipa_gg" to "国家知识产权局",
        "chinapostdoctor_tzgg" to "中国博士后网",
        "cscse_tzgg" to "中国留学网",
        "cast_tzgg" to "中国科协",
        "jxzzb_tzgg" to "江西省委组织部（赣鄱英才）",
        "jxhrss_zcxt" to "江西省职称申报评审系统",
        "mohrss_rcrs" to "人力资源和社会保障部（人才人事）",
        "cae_tzgg" to "中国工程院",
        "most_kjrcgz" to "科学技术部",
        "jshrss_rcrs" to "江苏省人力资源和社会保障厅",
        "zjrs_rcrs" to "浙江省人力资源和社会保障厅",
        "innocom_zcwj" to "高新技术企业认定工作网",
        "zjtx_tzgg" to "优质中小企业梯度培育平台",
        "miit_gg" to "工业和信息化部（公告）",
        "cqc_zxgg" to "中国质量认证中心",
        "cnca_tz" to "国家认证认可监督管理委员会（通知）",
        "cnca_gg" to "国家认证认可监督管理委员会（公告）",
        "mem_tzgg" to "应急管理部",
        "permit_mee_zytz" to "全国排污许可证管理信息平台",
        "mof_zcfb" to "财政部",
        "chinatax_jd" to "国家税务总局（政策解读）",
        "shanghai_gov_nw12344" to "上海市人民政府",
        "gd_tax_zcwj" to "国家税务总局广东省税务局",
        "zjzw_hqzc" to "浙江政务服务网（惠企政策）",
        "hn_gxt_zcfg" to "湖南省工业和信息化厅",
        "jzsc_mohurd_tzgg" to "全国建筑市场监管公共服务平台",
    )

    fun name(source: String?): String {
        val key = source?.trim().orEmpty()
        if (key.isEmpty()) return "未知来源"
        return NAMES[key] ?: key
    }
}
