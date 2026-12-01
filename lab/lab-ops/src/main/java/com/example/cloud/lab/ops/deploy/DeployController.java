package com.example.cloud.lab.ops.deploy;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 部署脚本浏览接口。
 *
 * <p>两个接口，一个列表一个详情，是「静态资源管理」最朴素的形态。
 * 之所以不用 Spring 的 {@code ResourceHttpRequestHandler} 直接把 {@code deploy/} 挂成静态目录，
 * 是因为<b>静态目录一旦挂出去，就没人再给它加白名单了</b>——
 * 本实验刻意走一遍「手写白名单」的流程，就是想让人记住目录穿越长什么样。</p>
 *
 * <p><b>错误码约定</b>（这也是运维接口该有的素质）：</p>
 * <ul>
 *   <li>名字不在白名单 → <b>400</b>，不是 404。区别很重要：
 *       404 告诉攻击者「这个路径存在但文件没有」，400 只说「你的请求非法」，
 *       不泄露目录结构。<b>安全类错误一律不透露细节</b>。</li>
 *   <li>文件确实不存在 → 404。这个可以透露，因为它只说明「你自己没放文件」。</li>
 *   <li>读取 IO 异常 → 500，但只回异常类型不回绝对路径。</li>
 * </ul>
 */
@RestController
@RequestMapping("/ops/deploy")
public class DeployController {

    private final DeployDocService service;
    private final OpsProperties props;

    public DeployController(DeployDocService service, OpsProperties props) {
        this.service = service;
        this.props = props;
    }

    /**
     * 列出 deploy 目录下的脚本。
     *
     * <p>返回字段刻意包含 {@code dir} 和 {@code dirExists}：
     * 真实排障时最常见的困惑是「我明明放了文件，为什么接口说没有」——
     * 十有八九是启动目录（{@code user.dir}）不对，
     * 把探测到的绝对路径直接回显出来，一眼就能定位。</p>
     */
    @GetMapping("/scripts")
    public ApiResult<Map<String, Object>> scripts() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> files = service.list();
        out.put("dir", service.deployDir().getAbsolutePath());
        out.put("count", files.size());
        out.put("files", files);
        out.put("status", service.status());
        out.put("whitelist", service.allowedNames());
        out.put("note", "白名单机制：只允许读取这里列出的文件名。"
                + "任何带 / 或 .. 的名字都会被拒绝——目录穿越防守的正确姿势是白名单而不是过滤 '..'。");
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    /**
     * 读取单个文件的全文。
     *
     * <p>注意 {@code @PathVariable} 只接一段路径，所以 {@code /ops/deploy/scripts/a/b}
     * 根本不会匹配到这个方法（会 404）；
     * 但 {@code ..%2F..%2Fetc%2Fpasswd} 这种<b>编码后的斜杠</b>会被 Tomcat 解码成
     * {@code ../../etc/passwd} 落进变量里，<b>所以编码攻击是真实存在的</b>。
     * 这里靠 {@link DeployDocService#read(String)} 的白名单挡住，路径校验只是第二道。</p>
     */
    @GetMapping("/scripts/{name}")
    public ResponseEntity<ApiResult<Map<String, Object>>> script(
            @PathVariable("name") String name,
            @RequestParam(value = "download", defaultValue = "false") boolean download) {
        try {
            String content = service.read(name);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("name", name);
            out.put("purpose", service.purposes().get(name));
            out.put("size", content == null ? 0 : content.getBytes("UTF-8").length);
            out.put("lines", content == null ? 0 : content.split("\n", -1).length);
            out.put("content", content);
            out.put("downloadHint", download ? "可另存为文件" : "使用 GET /ops/deploy/scripts/" + name);
            return ResponseEntity.ok(ApiResult.ok(out).withService(props.getServiceName()));
        } catch (IllegalArgumentException e) {
            // 白名单拒绝 / 路径越界：回 400，且不回显文件系统路径
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("name", name);
            out.put("reason", e.getMessage());
            out.put("whitelist", service.allowedNames());
            ApiResult<Map<String, Object>> body = ApiResult.fail(400,
                    "非法文件名，只允许白名单内的文件");
            body.setData(out);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body.withService(props.getServiceName()));
        } catch (java.io.FileNotFoundException e) {
            ApiResult<Map<String, Object>> body = ApiResult.fail(404, e.getMessage());
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body.withService(props.getServiceName()));
        } catch (Exception e) {
            // 只回类型与消息，不回 stacktrace：避免泄露内部路径
            ApiResult<Map<String, Object>> body = ApiResult.fail(500,
                    "读取失败: " + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body.withService(props.getServiceName()));
        }
    }
}
