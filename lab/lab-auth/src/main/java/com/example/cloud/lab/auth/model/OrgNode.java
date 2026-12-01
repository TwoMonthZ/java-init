package com.example.cloud.lab.auth.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 单位节点（组织树）。
 *
 * <p>{@code orgPath} 形如 {@code .1.5.6.}，{@code orgLevel} 就是层级。
 * 这两个冗余字段是"用空间换一次递归"：查"本单位及下级"时
 * 一条 {@code WHERE ORG_PATH LIKE '.1.5.%'} 就够了，不用递归 CTE，
 * 也不用把整棵树读到内存里再过滤。</p>
 */
public class OrgNode implements Serializable {

    private static final long serialVersionUID = 1L;

    public long orgId;
    public String orgCode;
    public String orgName;
    public Long parentId;
    public String orgPath;
    public int orgLevel;
    public String orgType;
    public Long leaderUserId;
    public int sortNo;
    public String status;
    public String remark;

    /** 树形接口里才有值；**扁平接口必须保持 null** */
    public List<OrgNode> children;

    public List<OrgNode> childrenOrEmpty() {
        if (children == null) {
            children = new ArrayList<OrgNode>();
        }
        return children;
    }

    /**
     * 浅拷贝（不复制 children，得到的一定是扁平节点）。
     *
     * <p>存在的唯一理由：{@code OrgService.nestedTree()} 需要在节点上挂 {@code children}
     * 才能拼出树，但那些节点对象本身来自两级缓存（L1 里持有的就是同一批对象实例）。
     * 若直接在缓存对象上挂 children，第一次调 {@code /auth/orgs/tree} 之后，
     * 缓存里的"扁平列表"就变成了树，后续 {@code /auth/orgs} 会返回嵌套结构——
     * 而且直到缓存过期或失效才恢复，属于典型的"跑一次就变味"的缓存污染。</p>
     */
    public OrgNode copyWithoutChildren() {
        OrgNode n = new OrgNode();
        n.orgId = orgId;
        n.orgCode = orgCode;
        n.orgName = orgName;
        n.parentId = parentId;
        n.orgPath = orgPath;
        n.orgLevel = orgLevel;
        n.orgType = orgType;
        n.leaderUserId = leaderUserId;
        n.sortNo = sortNo;
        n.status = status;
        n.remark = remark;
        n.children = null;
        return n;
    }
}
