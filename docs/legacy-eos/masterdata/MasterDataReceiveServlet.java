package com.sgtz.icpro.plan.masterdata;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;

import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 主数据接收接口（Servlet 版）。
 *
 * <p>用 Servlet 3.0 注解直接注册，不经过 resteasy，因此不依赖
 * restconfig.properties 注册，也不受 fastjson 版本冲突影响。</p>
 *
 * <p>映射 {@code /rest/services/masterdata/*} 比 resteasyservlet 的
 * {@code /rest/services/*} 更具体，Tomcat 按最长路径前缀优先匹配到这里，
 * 对外地址与原来的 REST 版完全一致：</p>
 * <pre>
 * POST /default/rest/services/masterdata/org       内部单位，modelCode=NEIBUDANWEI
 * POST /default/rest/services/masterdata/employee  员工，modelCode=YUANGONG
 * </pre>
 *
 * <p>部署后若被 EOS 登录过滤器拦截，需要把该路径加入
 * apps_config/default/config/user-config.xml 的 Login-Filter/Exclude。</p>
 */
@WebServlet(name = "MasterDataReceiveServlet", urlPatterns = "/rest/services/masterdata/*")
public class MasterDataReceiveServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    /** 供联调时探测地址是否可达 */
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        write(resp, "{\"code\":200,\"msg\":\"masterdata servlet ready\"}");
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        req.setCharacterEncoding("UTF-8");
        String body = readBody(req);
        String path = req.getPathInfo();
        String result;
        if (path == null || path.length() == 0 || "/".equals(path)) {
            result = "{\"code\":500,\"msg\":\"请指定接口：/org 或 /employee\",\"data\":[]}";
        } else if ("/org".equals(path)) {
            result = MasterDataReceiver.receiveOrg(body);
        } else if ("/employee".equals(path)) {
            result = MasterDataReceiver.receiveEmployee(body);
        } else {
            result = "{\"code\":500,\"msg\":\"未知接口：" + sanitize(path) + "\",\"data\":[]}";
        }
        write(resp, result);
    }

    private String readBody(HttpServletRequest req) throws IOException {
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = req.getReader();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    private void write(HttpServletResponse resp, String json) throws IOException {
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        try {
            out.write(json);
            out.flush();
        } finally {
            out.close();
        }
    }

    /** 只保留字母数字和斜杠，避免把请求路径原样回显到响应里 */
    private String sanitize(String path) {
        if (path == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.length() && i < 60; i++) {
            char c = path.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '/' || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
