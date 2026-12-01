package com.example.cloud.app.masterdata;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 主数据接收接口。
 *
 * <p>路径与生产完全一致，方便把控制台里的报文原样丢进来：</p>
 * <pre>
 * POST /rest/services/masterdata/org       内部单位，modelCode=NEIBUDANWEI
 * POST /rest/services/masterdata/employee  员工，modelCode=YUANGONG
 * GET  /rest/services/masterdata/          探活
 * </pre>
 */
@RestController
@RequestMapping(value = "/rest/services/masterdata", produces = "application/json;charset=UTF-8")
public class MasterDataController {

    private final MasterDataReceiver receiver;

    public MasterDataController(MasterDataReceiver receiver) {
        this.receiver = receiver;
    }

    @GetMapping("")
    public String ready() {
        return "{\"code\":200,\"msg\":\"masterdata servlet ready\"}";
    }

    @PostMapping(value = "/org", consumes = MediaType.APPLICATION_JSON_VALUE)
    public String receiveOrg(@RequestBody(required = false) String body) {
        return receiver.receiveOrg(body);
    }

    @PostMapping(value = "/employee", consumes = MediaType.APPLICATION_JSON_VALUE)
    public String receiveEmployee(@RequestBody(required = false) String body) {
        return receiver.receiveEmployee(body);
    }
}
