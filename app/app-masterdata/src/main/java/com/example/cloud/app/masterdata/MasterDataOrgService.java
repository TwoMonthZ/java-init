package com.example.cloud.app.masterdata;

import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.platform.common.cache.TwoLevelCacheManager;
import com.example.cloud.app.masterdata.model.OrgRecord;
import com.example.cloud.app.masterdata.store.MasterDataStore;

/**
 * 组织机构落库（对应 EOS 版 MasterDataOrgService）。
 *
 * <p>两条关键规则：</p>
 * <ol>
 *   <li>按 code upsert；</li>
 *   <li>上级不直接落 ORGID，而是先存 PORGCODE，整批入库后再回填 PARENTORGID、重建 ORGSEQ
 *       ——父节点可能在同批后来才到，边插边回填会把上级算空。</li>
 * </ol>
 *
 * <h3>缓存</h3>
 * <p>{@link #findOrg(String)} 走两级缓存（Caffeine 本地 + Redis 分布式），
 * 因为员工/任职推送时每条记录都要按单位代码反查机构，一批几百条会打出几百次
 * {@code SELECT * FROM ORG_ORGANIZATION WHERE ORGCODE = ?}。</p>
 * <p>写路径（{@link #save}、{@link #refillParent}、{@link #refillOrgSeq}）刻意<b>直接读库</b>，
 * 不走缓存：同一批报文里刚插入的机构必须立刻可见，从缓存读会拿到 null。
 * 整批处理完由 {@link #evictOrgCache()} 统一失效一次，避免逐条广播。</p>
 */
@Service
public class MasterDataOrgService {

    private static final Logger logger = LoggerFactory.getLogger(MasterDataOrgService.class);

    /** 缓存名，对应 application.yml 里 integrated.cache.ttls.masterdata-org */
    public static final String CACHE_ORG = "masterdata-org";

    private final MasterDataStore store;

    /**
     * 可以为 null：配置 integrated.cache.enabled=false 时容器里没有这个 Bean，
     * 此时退化为每次直接查库，功能不受影响。
     */
    @Autowired(required = false)
    private TwoLevelCacheManager cacheManager;

    public MasterDataOrgService(MasterDataStore store) {
        this.store = store;
    }

    /**
     * @return null 表示成功，非 null 为失败原因
     */
    public String save(JSONObject org) {
        String code = MasterDataUtil.trim(org.getString("code"));
        if (MasterDataUtil.isBlank(code)) {
            return "单位代码[code]为空";
        }
        try {
            String orgPath = MasterDataUtil.trim(org.getString("orgPath"));
            String dataStatus = MasterDataUtil.trim(org.getString("dataStatus"));
            String parentMgmtOrg = MasterDataUtil.trim(org.getString("parentMgmtOrg"));
            String orgType = MasterDataUtil.trim(org.getString("orgType"));
            String isVirtualOrg = MasterDataUtil.trim(org.getString("isVirtualOrg"));
            String orgName = MasterDataUtil.trim(org.getString("orgFullName"));
            if (MasterDataUtil.isBlank(orgName)) {
                // 名称缺省时用代码兜底，避免列表展示为空
                orgName = code;
            }

            String statusCode = MasterDataUtil.statusCode(dataStatus);
            String yesNo = MasterDataUtil.yesNoCode(isVirtualOrg);

            OrgRecord exists = store.findOrgByCode(code);
            OrgRecord rec = exists != null ? exists : new OrgRecord();
            if (exists == null) {
                rec.orgId = store.nextOrgId();
            }

            rec.code = code;
            rec.name = orgName;
            rec.shortName = MasterDataUtil.trim(org.getString("orgShortName"));
            rec.level = Integer.valueOf(MasterDataUtil.levelOf(orgPath));
            rec.orgType = MasterDataUtil.platformOrgType(orgType);
            rec.orgzType = MasterDataUtil.orgzTypeCode(orgType);
            rec.orgzDesc = MasterDataUtil.orgzDesc(orgType);
            rec.isVirtualOrg = yesNo;
            rec.isVirtualOrgDesc = MasterDataUtil.yesNoDescOf(yesNo);
            rec.orgOwned = MasterDataUtil.trim(org.getString("orgOwned"));
            rec.porgCode = parentMgmtOrg;
            rec.parentMgmtOrg = parentMgmtOrg;
            rec.unifiedCode = MasterDataUtil.trim(org.getString("unifiedCode"));
            rec.pidEquity = MasterDataUtil.trim(org.getString("pidEquity"));
            rec.pidConsolidate = MasterDataUtil.trim(org.getString("pidConsolidate"));
            rec.pidReportOrg = MasterDataUtil.trim(org.getString("pidReportOrg"));
            rec.status = statusCode;
            rec.statusDesc = MasterDataUtil.statusDescOf(statusCode);
            rec.recordUuid = MasterDataUtil.trim(org.getString("uuid"));
            rec.tenantId = MasterDataUtil.DEFAULT_TENANT;
            rec.pushTime = MasterDataUtil.pushTime(org.get("timestamp"));
            if (exists == null) {
                rec.seq = "." + rec.orgId + ".";
            }

            store.saveOrg(rec);
            logger.info("[MD-ORG] {} 单位 code={} orgId={}", exists == null ? "新增" : "更新", code, rec.orgId);
            return null;
        } catch (Throwable t) {
            logger.error("[MD-ORG] 单位[{}]落库失败", code, t);
            return "单位[" + code + "]落库失败：" + t.getMessage();
        }
    }

    /**
     * 回填 PARENTORGID：PORGCODE 与某条机构的 ORGCODE 相等时，取那条的 ORGID。
     *
     * <p>两个保护：</p>
     * <ul>
     *   <li>父不存在时保持原值，不清空；</li>
     *   <li>PORGCODE 等于自身 ORGCODE（主数据把顶级单位的上级填成自己）时视为顶级，不写，避免自环。</li>
     * </ul>
     */
    public void refillParent(String code) {
        if (MasterDataUtil.isBlank(code)) {
            return;
        }
        try {
            OrgRecord self = store.findOrgByCode(code);
            if (self == null || MasterDataUtil.isBlank(self.porgCode)) {
                return;
            }
            if (self.porgCode.equals(self.code)) {
                self.parentOrgId = null;
                store.saveOrg(self);
                return;
            }
            OrgRecord parent = store.findOrgByCode(self.porgCode);
            if (parent != null && parent.orgId != self.orgId) {
                self.parentOrgId = Long.valueOf(parent.orgId);
                store.saveOrg(self);
            }
        } catch (Throwable t) {
            logger.warn("[MD-ORG] 单位[{}]回填上级失败：{}", code, t.getMessage());
        }
    }

    /**
     * 重建 ORGSEQ，平台格式为 .ORGID.（如 .999.1001.）。
     * 必须在上级回填完成、按层级从浅到深调用，否则子节点会拿到父级旧值。
     */
    public void refillOrgSeq(String code) {
        if (MasterDataUtil.isBlank(code)) {
            return;
        }
        try {
            OrgRecord self = store.findOrgByCode(code);
            if (self == null) {
                return;
            }
            if (self.parentOrgId == null) {
                self.seq = "." + self.orgId + ".";
            } else {
                // 直接按 ID 查父节点：原实现遍历全表找，落库后等同于一次主键查询
                OrgRecord parent = store.findOrgById(self.parentOrgId.longValue());
                if (parent != null) {
                    String parentSeq = MasterDataUtil.isBlank(parent.seq)
                            ? "." + parent.orgId + "." : parent.seq;
                    self.seq = parentSeq + self.orgId + ".";
                }
            }
            store.saveOrg(self);
        } catch (Throwable t) {
            logger.warn("[MD-ORG] 单位[{}]重建ORGSEQ失败：{}", code, t.getMessage());
        }
    }

    /**
     * 按代码或名称查机构（员工/任职反查用），走两级缓存。
     *
     * <p>缓存的是"查得到"的结果；查不到时 loader 返回 null，
     * 两层缓存都不写，下次仍会实查——否则一次推送里的临时缺口会被缓存成
     * "这个单位不存在"，后续同一批的员工全部解析不到机构。</p>
     */
    public OrgRecord findOrg(final String codeOrName) {
        if (MasterDataUtil.isBlank(codeOrName)) {
            return null;
        }
        if (cacheManager == null) {
            return store.findOrgByCodeOrName(codeOrName);
        }
        String key = codeOrName.trim();
        return cacheManager.get(CACHE_ORG, key, OrgRecord.class, new Supplier<OrgRecord>() {
            @Override
            public OrgRecord get() {
                return store.findOrgByCodeOrName(codeOrName);
            }
        });
    }

    /**
     * 整批失效机构缓存。
     *
     * <p>一批报文处理完调用一次即可：本地 Caffeine 全清 + Redis 前缀批量删除
     * + 向其它实例广播失效。逐条失效会把 Redis 和广播打爆，而且批内数据本来就
     * 需要全部刷新。</p>
     */
    public void evictOrgCache() {
        if (cacheManager == null) {
            return;
        }
        try {
            cacheManager.evictAll(CACHE_ORG);
        } catch (Throwable t) {
            logger.warn("[MD-ORG] 机构缓存失效失败：{}", t.getMessage());
        }
    }
}
