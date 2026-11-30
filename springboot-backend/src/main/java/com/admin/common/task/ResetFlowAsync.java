package com.admin.common.task;

import com.admin.common.utils.GostUtil;
import com.admin.entity.Forward;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.service.ForwardService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.admin.service.UserTunnelService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;

@Slf4j
@Configuration
@EnableScheduling
public class ResetFlowAsync {

    @Resource
    UserService userService;

    @Resource
    UserTunnelService userTunnelService;

    @Resource
    ForwardService forwardService;

    @Resource
    TunnelService tunnelService;

    /**
     * 每天0点执行流量重置任务
     * 查询出用户和隧道的重置流量日期是今天的数据，将上下流量重置为0
     * 考虑当月是29、30天，但是选择是31的这种边界情况
     * 
     * 并发安全说明：
     * - 使用setSql()进行原子SQL更新，只更新流量字段(in_flow, out_flow)
     * - 不会影响DelayQueueManager的到期任务对status等其他字段的更新
     * - 避免了并发修改导致的数据覆盖问题
     */
    @javax.annotation.Resource private com.admin.service.BillingCycle cycles;
    @javax.annotation.Resource private org.springframework.jdbc.core.JdbcTemplate db;

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    @Scheduled(cron = "5 0 0 * * ?")
    public void reset_flow() {
        LocalDate today = LocalDate.now();
        for (boolean grant : new boolean[]{false, true}) {
            var ids = db.queryForList("SELECT id FROM " + (grant ? "user_tunnel" : "user") + " WHERE flow_reset_time BETWEEN 1 AND 31", Long.class);
            for (long id : ids) {
                try { cycles.settle(grant, id, today); }
                catch (RuntimeException error) { log.warn("周期结转失败 grant={} id={}", grant, id, error); }
            }
        }
        user();
        userTunnel();
    }

    @javax.annotation.Resource
    private com.admin.service.QuotaPauseService quotaPause;

    public void user() {
        long now = System.currentTimeMillis();
        for (User user : userService.list(new QueryWrapper<User>().ne("role_id", 0).eq("status", 1).le("exp_time", now))) {
            expireOne("user",user.getId(),()->quotaPause.expireUser(user.getId(),now));
        }
    }

    public void userTunnel() {
        long now = System.currentTimeMillis();
        for (UserTunnel grant : userTunnelService.list(new QueryWrapper<UserTunnel>().eq("status", 1).le("exp_time", now))) {
            expireOne("grant",grant.getId(),()->quotaPause.expireGrant(grant,now));
        }
    }
    private void expireOne(String kind,long id,Runnable action){
        for(int attempt=0;attempt<2;attempt++){
            try{action.run();return;}catch(RuntimeException failure){
                boolean retry=false;
                for(Throwable t=failure;t!=null;t=t.getCause())
                    if(t instanceof java.sql.SQLException sql && sql.getErrorCode()==1213 && "40001".equals(sql.getSQLState()))retry=true;
                if(!retry || attempt==1){log.warn("到期处理失败 {} {} {}",kind,id,failure.getClass().getSimpleName());return;}
            }
        }
    }
}
