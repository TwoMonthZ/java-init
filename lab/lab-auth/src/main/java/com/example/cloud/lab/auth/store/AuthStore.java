package com.example.cloud.lab.auth.store;

import com.example.cloud.lab.auth.model.OrgNode;
import com.example.cloud.lab.auth.model.PermRecord;
import com.example.cloud.lab.auth.model.RoleRecord;
import com.example.cloud.lab.auth.model.RoleView;
import com.example.cloud.lab.auth.model.UserRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 权限服务的全部 SQL 都在这里。
 *
 * <p>为什么不拆成 UserStore / OrgStore / RoleStore 三个：这四类数据是强耦合的
 * （用户带单位名、角色带权限数、权限包要连三张表），拆开以后跨 Store 的调用
 * 比 SQL 本身还长。一个类、按业务分节，反而更好读。</p>
 *
 * <p><b>所有 SQL 都用 ? 占位符，任何外部字符串都不拼进 SQL。</b>
 * 唯一拼进去的是排序方向这种受控枚举（且只接受 asc/desc 两个值）。
 * 批量 in 查询是把 ? 展开成 ?,?,? 再按序传参，不是把 id 拼成字符串。</p>
 */
@Repository
public class AuthStore {

    private final JdbcTemplate jdbc;

    public AuthStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ================================================================ 用户

    private static final String USER_COLUMNS =
            "u.USER_ID, u.USERNAME, u.PASSWORD, u.REAL_NAME, u.ORG_ID, o.ORG_NAME, "
            + "u.EMAIL, u.MOBILE, u.STATUS, u.LOGIN_FAIL_COUNT, u.LOCK_UNTIL, "
            + "u.LAST_LOGIN_TIME, u.LAST_LOGIN_IP, u.PASSWORD_UPDATE_TIME, u.CREATETIME";

    private static final String USER_FROM =
            " FROM auth_user u LEFT JOIN auth_org o ON o.ORG_ID = u.ORG_ID ";

    private static final RowMapper<UserRecord> USER_MAPPER = new RowMapper<UserRecord>() {
        @Override
        public UserRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            UserRecord r = new UserRecord();
            r.userId = rs.getLong("USER_ID");
            r.username = rs.getString("USERNAME");
            r.password = rs.getString("PASSWORD");
            r.realName = rs.getString("REAL_NAME");
            long orgId = rs.getLong("ORG_ID");
            r.orgId = rs.wasNull() ? null : Long.valueOf(orgId);
            r.orgName = rs.getString("ORG_NAME");
            r.email = rs.getString("EMAIL");
            r.mobile = rs.getString("MOBILE");
            r.status = rs.getString("STATUS");
            r.loginFailCount = rs.getInt("LOGIN_FAIL_COUNT");
            r.lockUntil = toDate(rs.getTimestamp("LOCK_UNTIL"));
            r.lastLoginTime = toDate(rs.getTimestamp("LAST_LOGIN_TIME"));
            r.lastLoginIp = rs.getString("LAST_LOGIN_IP");
            r.passwordUpdateTime = toDate(rs.getTimestamp("PASSWORD_UPDATE_TIME"));
            r.createTime = toDate(rs.getTimestamp("CREATETIME"));
            return r;
        }
    };

    public UserRecord findUserByUsername(String username) {
        List<UserRecord> rows = jdbc.query(
                "SELECT " + USER_COLUMNS + USER_FROM + " WHERE u.USERNAME = ?", USER_MAPPER, username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public UserRecord findUserById(long userId) {
        List<UserRecord> rows = jdbc.query(
                "SELECT " + USER_COLUMNS + USER_FROM + " WHERE u.USER_ID = ?", USER_MAPPER, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 分页查询用户；keyword 匹配登录名 / 姓名 / 邮箱；orgIds 非空时限定可见单位 */
    public List<UserRecord> pageUsers(String keyword, List<Long> orgIds, int offset, int limit) {
        List<Object> args = new ArrayList<Object>();
        String where = userWhere(keyword, orgIds, args);
        args.add(Integer.valueOf(limit));
        args.add(Integer.valueOf(offset));
        return jdbc.query("SELECT " + USER_COLUMNS + USER_FROM + where
                + " ORDER BY u.USER_ID LIMIT ? OFFSET ?", USER_MAPPER, args.toArray());
    }

    public int countUsers(String keyword, List<Long> orgIds) {
        List<Object> args = new ArrayList<Object>();
        String where = userWhere(keyword, orgIds, args);
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_user u " + where, Integer.class, args.toArray());
        return n == null ? 0 : n.intValue();
    }

    /**
     * 拼 WHERE 子句。
     *
     * <p>注意这里拼的只有结构（? 占位符、AND、括号），<b>没有任何外部值</b>；
     * keyword 与 orgIds 的值统一进 args 列表。orgIds 为空列表表示"什么也看不到"，
     * 为 null 表示"不限制"——这两个语义必须区分开，否则数据权限会失效。</p>
     */
    private String userWhere(String keyword, List<Long> orgIds, List<Object> args) {
        StringBuilder sb = new StringBuilder(" WHERE 1 = 1 ");
        if (keyword != null && keyword.trim().length() > 0) {
            sb.append(" AND (u.USERNAME LIKE ? OR u.REAL_NAME LIKE ? OR u.EMAIL LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (orgIds != null) {
            if (orgIds.isEmpty()) {
                // 可见单位为空 = 一条也看不到。用 1=0 而不是跳过条件，
                // 否则"没有可见单位"会退化成"看到全部"，这是最典型的数据越权。
                sb.append(" AND 1 = 0 ");
            } else {
                sb.append(" AND u.ORG_ID IN (");
                for (int i = 0; i < orgIds.size(); i++) {
                    sb.append(i == 0 ? "?" : ",?");
                    args.add(orgIds.get(i));
                }
                sb.append(") ");
            }
        }
        return sb.toString();
    }

    public long insertUser(UserRecord r, String encodedPassword) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO auth_user (USERNAME, PASSWORD, REAL_NAME, ORG_ID, EMAIL, MOBILE, STATUS, "
                    + "PASSWORD_UPDATE_TIME) VALUES (?,?,?,?,?,?,?, NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, r.username);
            ps.setString(2, encodedPassword);
            ps.setString(3, r.realName);
            if (r.orgId == null) {
                ps.setNull(4, java.sql.Types.BIGINT);
            } else {
                ps.setLong(4, r.orgId.longValue());
            }
            ps.setString(5, r.email);
            ps.setString(6, r.mobile);
            ps.setString(7, r.status);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? -1L : key.longValue();
    }

    public int updateUser(UserRecord r) {
        return jdbc.update(
                "UPDATE auth_user SET REAL_NAME = ?, ORG_ID = ?, EMAIL = ?, MOBILE = ?, STATUS = ? WHERE USER_ID = ?",
                r.realName,
                r.orgId,
                r.email,
                r.mobile,
                r.status,
                Long.valueOf(r.userId));
    }

    public int deleteUser(long userId) {
        jdbc.update("DELETE FROM auth_user_role WHERE USER_ID = ?", userId);
        return jdbc.update("DELETE FROM auth_user WHERE USER_ID = ?", userId);
    }

    public int updatePassword(long userId, String encodedPassword) {
        return jdbc.update(
                "UPDATE auth_user SET PASSWORD = ?, PASSWORD_UPDATE_TIME = NOW(), "
                + "LOGIN_FAIL_COUNT = 0, LOCK_UNTIL = NULL WHERE USER_ID = ?",
                encodedPassword, Long.valueOf(userId));
    }

    public int updateStatus(long userId, String status) {
        return jdbc.update("UPDATE auth_user SET STATUS = ? WHERE USER_ID = ?", status, Long.valueOf(userId));
    }

    /** 登录成功后：记录登录时间/IP，清零失败计数与其锁定 */
    public int markLoginSuccess(long userId, String ip) {
        return jdbc.update(
                "UPDATE auth_user SET LAST_LOGIN_TIME = NOW(), LAST_LOGIN_IP = ?, "
                + "LOGIN_FAIL_COUNT = 0, LOCK_UNTIL = NULL WHERE USER_ID = ?",
                ip, Long.valueOf(userId));
    }

    /** 登录失败：失败计数 +1 */
    public int increaseFailCount(long userId) {
        return jdbc.update("UPDATE auth_user SET LOGIN_FAIL_COUNT = LOGIN_FAIL_COUNT + 1 WHERE USER_ID = ?",
                Long.valueOf(userId));
    }

    /** 锁定到指定时间；同时把失败计数清零，解锁后重新计数 */
    public int lockUser(long userId, Timestamp until) {
        return jdbc.update("UPDATE auth_user SET LOCK_UNTIL = ?, LOGIN_FAIL_COUNT = 0 WHERE USER_ID = ?",
                until, Long.valueOf(userId));
    }

    public int countUsers() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_user", Integer.class);
        return n == null ? 0 : n.intValue();
    }

    // ================================================================ 用户-角色

    /** 某用户的角色列表（含数据范围） */
    public List<RoleView> rolesOfUser(long userId) {
        return jdbc.query(
                "SELECT r.ROLE_ID, r.ROLE_CODE, r.ROLE_NAME, r.DATA_SCOPE "
                + "FROM auth_user_role ur JOIN auth_role r ON r.ROLE_ID = ur.ROLE_ID "
                + "WHERE ur.USER_ID = ? AND r.STATUS = '01' ORDER BY r.SORT_NO, r.ROLE_ID",
                new RowMapper<RoleView>() {
                    @Override
                    public RoleView mapRow(ResultSet rs, int rowNum) throws SQLException {
                        RoleView v = new RoleView();
                        v.roleId = rs.getLong("ROLE_ID");
                        v.roleCode = rs.getString("ROLE_CODE");
                        v.roleName = rs.getString("ROLE_NAME");
                        v.dataScope = rs.getString("DATA_SCOPE");
                        return v;
                    }
                }, Long.valueOf(userId));
    }

    /** 批量取多个用户的角色，避免列表页 N+1 查询 */
    public List<Object[]> rolesOfUsers(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return new ArrayList<Object[]>();
        }
        List<Object> args = new ArrayList<Object>(userIds);
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < userIds.size(); i++) {
            in.append(i == 0 ? "?" : ",?");
        }
        return jdbc.query(
                "SELECT ur.USER_ID, r.ROLE_ID, r.ROLE_CODE, r.ROLE_NAME, r.DATA_SCOPE "
                + "FROM auth_user_role ur JOIN auth_role r ON r.ROLE_ID = ur.ROLE_ID "
                + "WHERE ur.USER_ID IN (" + in + ") AND r.STATUS = '01' ORDER BY r.SORT_NO, r.ROLE_ID",
                new RowMapper<Object[]>() {
                    @Override
                    public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new Object[]{
                                Long.valueOf(rs.getLong("USER_ID")),
                                new RoleView(rs.getLong("ROLE_ID"), rs.getString("ROLE_CODE"),
                                        rs.getString("ROLE_NAME"), rs.getString("DATA_SCOPE"))
                        };
                    }
                }, args.toArray());
    }

    public List<Long> roleIdsOfUser(long userId) {
        return jdbc.queryForList("SELECT ROLE_ID FROM auth_user_role WHERE USER_ID = ?", Long.class,
                Long.valueOf(userId));
    }

    /** 重置某用户的角色（先删后插，整体替换） */
    public void replaceUserRoles(long userId, List<Long> roleIds) {
        jdbc.update("DELETE FROM auth_user_role WHERE USER_ID = ?", Long.valueOf(userId));
        if (roleIds == null || roleIds.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<Object[]>();
        for (Long rid : roleIds) {
            if (rid != null) {
                batch.add(new Object[]{Long.valueOf(userId), rid});
            }
        }
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("INSERT IGNORE INTO auth_user_role (USER_ID, ROLE_ID) VALUES (?, ?)", batch);
        }
    }

    /** 拥有某个角色的所有用户ID（改角色权限后要失效这些人的权限包） */
    public List<Long> userIdsOfRole(long roleId) {
        return jdbc.queryForList("SELECT USER_ID FROM auth_user_role WHERE ROLE_ID = ?", Long.class,
                Long.valueOf(roleId));
    }

    // ================================================================ 权限码

    /**
     * 某用户的全部权限码。
     *
     * <p>超管（角色编码 {@code SUPER_ADMIN}）直接返回通配符 {@code "*"}：
     * 虽然种子脚本里已经用 {@code INSERT ... SELECT PERM_ID FROM auth_perm} 给了
     * 超管全部权限，但那只覆盖"脚本执行的那一刻"。以后运维在库里手工加一条新权限，
     * 超管就得等人再授权一次——用通配符可以彻底避免这类"新功能上线超管反而没权限"
     * 的诡异事故。</p>
     */
    public List<String> permCodesOfUser(long userId) {
        List<String> roleCodes = jdbc.queryForList(
                "SELECT r.ROLE_CODE FROM auth_user_role ur JOIN auth_role r ON r.ROLE_ID = ur.ROLE_ID "
                + "WHERE ur.USER_ID = ? AND r.STATUS = '01'", String.class, Long.valueOf(userId));
        if (roleCodes.contains("SUPER_ADMIN")) {
            List<String> only = new ArrayList<String>();
            only.add("*");
            return only;
        }
        return jdbc.queryForList(
                "SELECT DISTINCT p.PERM_CODE FROM auth_user_role ur "
                + "JOIN auth_role r ON r.ROLE_ID = ur.ROLE_ID AND r.STATUS = '01' "
                + "JOIN auth_role_perm rp ON rp.ROLE_ID = r.ROLE_ID "
                + "JOIN auth_perm p ON p.PERM_ID = rp.PERM_ID "
                + "WHERE ur.USER_ID = ? ORDER BY p.PERM_CODE",
                String.class, Long.valueOf(userId));
    }

    /** 某角色拥有的权限ID（分配权限弹窗回填） */
    public List<Long> permIdsOfRole(long roleId) {
        return jdbc.queryForList("SELECT PERM_ID FROM auth_role_perm WHERE ROLE_ID = ? ORDER BY PERM_ID",
                Long.class, Long.valueOf(roleId));
    }

    public void replaceRolePerms(long roleId, List<Long> permIds) {
        jdbc.update("DELETE FROM auth_role_perm WHERE ROLE_ID = ?", Long.valueOf(roleId));
        if (permIds == null || permIds.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<Object[]>();
        for (Long pid : permIds) {
            if (pid != null) {
                batch.add(new Object[]{Long.valueOf(roleId), pid});
            }
        }
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("INSERT IGNORE INTO auth_role_perm (ROLE_ID, PERM_ID) VALUES (?, ?)", batch);
        }
    }

    // ================================================================ 单位

    private static final String ORG_COLUMNS =
            "ORG_ID, ORG_CODE, ORG_NAME, PARENT_ID, ORG_PATH, ORG_LEVEL, ORG_TYPE, "
            + "LEADER_USER_ID, SORT_NO, STATUS, REMARK";

    private static final RowMapper<OrgNode> ORG_MAPPER = new RowMapper<OrgNode>() {
        @Override
        public OrgNode mapRow(ResultSet rs, int rowNum) throws SQLException {
            OrgNode n = new OrgNode();
            n.orgId = rs.getLong("ORG_ID");
            n.orgCode = rs.getString("ORG_CODE");
            n.orgName = rs.getString("ORG_NAME");
            long pid = rs.getLong("PARENT_ID");
            n.parentId = rs.wasNull() ? null : Long.valueOf(pid);
            n.orgPath = rs.getString("ORG_PATH");
            n.orgLevel = rs.getInt("ORG_LEVEL");
            n.orgType = rs.getString("ORG_TYPE");
            long leader = rs.getLong("LEADER_USER_ID");
            n.leaderUserId = rs.wasNull() ? null : Long.valueOf(leader);
            n.sortNo = rs.getInt("SORT_NO");
            n.status = rs.getString("STATUS");
            n.remark = rs.getString("REMARK");
            return n;
        }
    };

    public List<OrgNode> allOrgs() {
        return jdbc.query("SELECT " + ORG_COLUMNS + " FROM auth_org ORDER BY ORG_LEVEL, SORT_NO, ORG_ID",
                ORG_MAPPER);
    }

    public OrgNode findOrgById(long orgId) {
        List<OrgNode> rows = jdbc.query("SELECT " + ORG_COLUMNS + " FROM auth_org WHERE ORG_ID = ?",
                ORG_MAPPER, Long.valueOf(orgId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public OrgNode findOrgByCode(String orgCode) {
        List<OrgNode> rows = jdbc.query("SELECT " + ORG_COLUMNS + " FROM auth_org WHERE ORG_CODE = ?",
                ORG_MAPPER, orgCode);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 某单位的子单位个数（删除前校验） */
    public int countChildOrgs(long orgId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_org WHERE PARENT_ID = ?", Integer.class,
                Long.valueOf(orgId));
        return n == null ? 0 : n.intValue();
    }

    /** 某单位下的用户个数（删除前校验） */
    public int countUsersOfOrg(long orgId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_user WHERE ORG_ID = ?", Integer.class,
                Long.valueOf(orgId));
        return n == null ? 0 : n.intValue();
    }

    public long insertOrg(OrgNode n) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO auth_org (ORG_CODE, ORG_NAME, PARENT_ID, ORG_PATH, ORG_LEVEL, ORG_TYPE, "
                    + "LEADER_USER_ID, SORT_NO, STATUS, REMARK) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, n.orgCode);
            ps.setString(2, n.orgName);
            if (n.parentId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, n.parentId.longValue());
            }
            ps.setString(4, n.orgPath == null || n.orgPath.length() == 0 ? "." : n.orgPath);
            ps.setInt(5, n.orgLevel);
            ps.setString(6, n.orgType);
            if (n.leaderUserId == null) {
                ps.setNull(7, java.sql.Types.BIGINT);
            } else {
                ps.setLong(7, n.leaderUserId.longValue());
            }
            ps.setInt(8, n.sortNo);
            ps.setString(9, n.status);
            ps.setString(10, n.remark);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? -1L : key.longValue();
    }

    public int updateOrg(OrgNode n) {
        return jdbc.update(
                "UPDATE auth_org SET ORG_NAME = ?, PARENT_ID = ?, ORG_PATH = ?, ORG_LEVEL = ?, "
                + "ORG_TYPE = ?, LEADER_USER_ID = ?, SORT_NO = ?, STATUS = ?, REMARK = ? WHERE ORG_ID = ?",
                n.orgName, n.parentId, n.orgPath, Integer.valueOf(n.orgLevel), n.orgType, n.leaderUserId,
                Integer.valueOf(n.sortNo), n.status, n.remark, Long.valueOf(n.orgId));
    }

    /** 只改路径与层级（移动单位后，整棵子树的路径都要重算，逐条更新） */
    public void updateOrgPath(long orgId, String orgPath, int orgLevel) {
        jdbc.update("UPDATE auth_org SET ORG_PATH = ?, ORG_LEVEL = ? WHERE ORG_ID = ?",
                orgPath, Integer.valueOf(orgLevel), Long.valueOf(orgId));
    }

    public int deleteOrg(long orgId) {
        return jdbc.update("DELETE FROM auth_org WHERE ORG_ID = ?", Long.valueOf(orgId));
    }

    public int countOrgs() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_org", Integer.class);
        return n == null ? 0 : n.intValue();
    }

    // ================================================================ 角色

    private static final String ROLE_COLUMNS = "ROLE_ID, ROLE_CODE, ROLE_NAME, DATA_SCOPE, STATUS, SORT_NO, REMARK";

    private static final RowMapper<RoleRecord> ROLE_MAPPER = new RowMapper<RoleRecord>() {
        @Override
        public RoleRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            RoleRecord r = new RoleRecord();
            r.roleId = rs.getLong("ROLE_ID");
            r.roleCode = rs.getString("ROLE_CODE");
            r.roleName = rs.getString("ROLE_NAME");
            r.dataScope = rs.getString("DATA_SCOPE");
            r.status = rs.getString("STATUS");
            r.sortNo = rs.getInt("SORT_NO");
            r.remark = rs.getString("REMARK");
            return r;
        }
    };

    /** 角色列表（带权限数） */
    public List<RoleRecord> allRoles() {
        return jdbc.query(
                "SELECT r.ROLE_ID, r.ROLE_CODE, r.ROLE_NAME, r.DATA_SCOPE, r.STATUS, r.SORT_NO, r.REMARK, "
                + "(SELECT COUNT(1) FROM auth_role_perm rp WHERE rp.ROLE_ID = r.ROLE_ID) AS PERM_COUNT "
                + "FROM auth_role r ORDER BY r.SORT_NO, r.ROLE_ID",
                new RowMapper<RoleRecord>() {
                    @Override
                    public RoleRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
                        RoleRecord r = ROLE_MAPPER.mapRow(rs, rowNum);
                        r.permCount = rs.getInt("PERM_COUNT");
                        return r;
                    }
                });
    }

    public RoleRecord findRoleById(long roleId) {
        List<RoleRecord> rows = jdbc.query("SELECT " + ROLE_COLUMNS + " FROM auth_role WHERE ROLE_ID = ?",
                ROLE_MAPPER, Long.valueOf(roleId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public RoleRecord findRoleByCode(String roleCode) {
        List<RoleRecord> rows = jdbc.query("SELECT " + ROLE_COLUMNS + " FROM auth_role WHERE ROLE_CODE = ?",
                ROLE_MAPPER, roleCode);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insertRole(RoleRecord r) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO auth_role (ROLE_CODE, ROLE_NAME, DATA_SCOPE, STATUS, SORT_NO, REMARK) "
                    + "VALUES (?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, r.roleCode);
            ps.setString(2, r.roleName);
            ps.setString(3, r.dataScope);
            ps.setString(4, r.status);
            ps.setInt(5, r.sortNo);
            ps.setString(6, r.remark);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? -1L : key.longValue();
    }

    public int updateRole(RoleRecord r) {
        return jdbc.update(
                "UPDATE auth_role SET ROLE_NAME = ?, DATA_SCOPE = ?, STATUS = ?, SORT_NO = ?, REMARK = ? "
                + "WHERE ROLE_ID = ?",
                r.roleName, r.dataScope, r.status, Integer.valueOf(r.sortNo), r.remark, Long.valueOf(r.roleId));
    }

    public int deleteRole(long roleId) {
        jdbc.update("DELETE FROM auth_role_perm WHERE ROLE_ID = ?", Long.valueOf(roleId));
        jdbc.update("DELETE FROM auth_user_role WHERE ROLE_ID = ?", Long.valueOf(roleId));
        return jdbc.update("DELETE FROM auth_role WHERE ROLE_ID = ?", Long.valueOf(roleId));
    }

    public int countRoles() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_role", Integer.class);
        return n == null ? 0 : n.intValue();
    }

    // ================================================================ 权限

    private static final RowMapper<PermRecord> PERM_MAPPER = new RowMapper<PermRecord>() {
        @Override
        public PermRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            PermRecord p = new PermRecord();
            p.permId = rs.getLong("PERM_ID");
            p.permCode = rs.getString("PERM_CODE");
            p.permName = rs.getString("PERM_NAME");
            p.permType = rs.getString("PERM_TYPE");
            p.parentId = rs.getLong("PARENT_ID");
            p.path = rs.getString("PATH");
            p.httpMethod = rs.getString("HTTP_METHOD");
            p.sortNo = rs.getInt("SORT_NO");
            return p;
        }
    };

    public List<PermRecord> allPerms() {
        return jdbc.query(
                "SELECT PERM_ID, PERM_CODE, PERM_NAME, PERM_TYPE, PARENT_ID, PATH, HTTP_METHOD, SORT_NO "
                + "FROM auth_perm ORDER BY SORT_NO, PERM_ID", PERM_MAPPER);
    }

    /** 只取权限码（建权限包时用，不拉整行） */
    public Set<String> allPermCodes() {
        return new LinkedHashSet<String>(jdbc.queryForList(
                "SELECT PERM_CODE FROM auth_perm ORDER BY PERM_CODE", String.class));
    }

    public int countPerms() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM auth_perm", Integer.class);
        return n == null ? 0 : n.intValue();
    }

    // ================================================================ 工具

    private static java.util.Date toDate(Timestamp ts) {
        return ts == null ? null : new java.util.Date(ts.getTime());
    }
}
