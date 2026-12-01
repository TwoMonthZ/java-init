package com.sgtz.icpro.plan.masterdata;

import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;

import com.eos.system.annotation.Bizlet;

/**
 * 主数据接收接口（REST / JAX-RS 版）。
 *
 * <p>实际报文处理逻辑在 {@link MasterDataReceiver}，Servlet 入口
 * {@link MasterDataReceiveServlet} 与本类共用同一份实现。</p>
 *
 * <p>本类能否生效取决于 resteasy 是否可用，历史上受两个问题影响：
 * restconfig.properties 注册被部署包覆盖、fastjson 双版本导致 servlet 初始化失败。
 * 线上以 Servlet 版为主（注解注册，不依赖 restconfig）。</p>
 */
@Path(value = "/rest/services/masterdata")
@Produces({"application/json;charset=utf-8"})
@Bizlet("")
public class MasterDataReceiveInterface {

    @POST
    @Path("/org")
    @Bizlet("")
    public String receiveOrg(String body) {
        return MasterDataReceiver.receiveOrg(body);
    }

    @POST
    @Path("/employee")
    @Bizlet("")
    public String receiveEmployee(String body) {
        return MasterDataReceiver.receiveEmployee(body);
    }
}
