package com.admin.common.task;

import com.admin.common.dto.*;
import com.admin.common.lang.R;
import com.admin.common.utils.GostUtil;
import com.admin.entity.*;
import com.admin.service.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Slf4j
@Service
public class CheckGostConfigAsync {

    @Resource
    private NodeService nodeService;

    @Resource
    @Lazy
    private ForwardService forwardService;

    @Resource
    @Lazy
    private SpeedLimitService speedLimitService;

    @Resource
    @Lazy
    private TunnelService tunnelService;



    /**
     * 清理孤立的Gost配置项
     */
    @Async
    public void cleanNodeConfigs(String node_id, GostConfigDto gostConfig) {
        log.debug("收到节点 {} 配置快照", node_id);
        Node node = nodeService.getById(node_id);
        if (node != null) {
            cleanOrphans(gostConfig.getServices(),node,false);
            cleanOrphans(gostConfig.getChains(),node,true);
            cleanOrphanedLimiters(gostConfig, node);
        }
    }

    @Resource private ForwardIntentService intents;
    private static final java.util.regex.Pattern MANAGED = java.util.regex.Pattern.compile(
        "([1-9][0-9]{0,18})_([1-9][0-9]{0,9})_(0|[1-9][0-9]{0,9})_(tcp|udp|tls|chains)");

    private void cleanOrphans(List<ConfigItem> items, Node node, boolean chain){
        if(items==null)return;
        for(ConfigItem item:items){
            if(item==null || item.getName()==null)continue;
            var match=MANAGED.matcher(item.getName());
            if(!match.matches() || chain!="chains".equals(match.group(4)))continue;
            long id;
            try {
                id=Long.parseLong(match.group(1));
                Integer.parseInt(match.group(2)); Integer.parseInt(match.group(3));
            } catch(NumberFormatException invalid){continue;}
            if(!intents.claim(id))continue;
            try {
                if(forwardService.getById(id)!=null || intents.operation(id)!=null)continue;
                String name=item.getName();
                var payload=chain?java.util.Map.of("chain",name):java.util.Map.of("services",List.of(name));
                GostDto ack=com.admin.common.utils.WebSocketServer.send_msg(node.getId(),payload,chain?"DeleteChains":"DeleteService");
                log.debug("快照清理节点 {} 资源 {} 结果 {}",node.getId(),name,ack==null?null:ack.getCode());
            }catch(RuntimeException failure){log.warn("快照清理规则 {} 失败 {}",id,failure.getClass().getSimpleName());}
            finally{intents.release(id);}
        }
    }

    /**
     * 清理孤立的限流器
     */
    private void cleanOrphanedLimiters(GostConfigDto gostConfig, Node node) {
        if (gostConfig.getLimiters() == null) {
            return;
        }
        

        for (ConfigItem limiter : gostConfig.getLimiters()) {
            safeExecute(() -> {
                if (limiter != null && limiter.getName() != null && limiter.getName().matches("[1-9][0-9]{0,18}"))
                    speedLimitService.removeStaleDefinition(node.getId(), Long.parseLong(limiter.getName()));
            }, "清理限流器 " + limiter.getName());
        }
    }

    /**
     * 同步限流器
     */
    private void syncLimiters(GostConfigDto gostConfig, Node node) {
        List<Tunnel> tunnelList = tunnelService.list(new QueryWrapper<Tunnel>().eq("in_node_id", node.getId()));
        if (tunnelList == null || tunnelList.isEmpty()) return;
        safeExecute(() -> {
            StringBuilder tunnelIds = new StringBuilder();
            for (Tunnel tunnel : tunnelList) {
                tunnelIds.append(tunnel.getId()).append(",");
            }
            String ids = tunnelIds.deleteCharAt(tunnelIds.length() - 1).toString();
            List<SpeedLimit> speedLimits = speedLimitService.list(new QueryWrapper<SpeedLimit>().in("tunnel_id", ids));
            if (speedLimits != null && !speedLimits.isEmpty()) {
                List<ConfigItem> limiters = gostConfig.getLimiters();
                List<Long> limiters_ids = new ArrayList<>();
                List<Long>  speedLimits_ids = new ArrayList<>();
                if (limiters != null){
                    for (ConfigItem limiter : limiters) {
                        limiters_ids.add(Long.valueOf(limiter.getName()));
                    }
                }
                for (SpeedLimit speedLimit : speedLimits) {
                    speedLimits_ids.add(speedLimit.getId());
                }
                List<Long> diff = new ArrayList<>(speedLimits_ids);
                diff.removeAll(limiters_ids);
                log.debug("缺失的限流器: {}", diff);
                if (!diff.isEmpty()) {

                    for (Long speed_id : diff) {
                        SpeedLimit speedLimit = speedLimitService.getById(speed_id);
                        if (speedLimit != null) {
                            SpeedLimitUpdateDto speedLimitUpdateDto = new SpeedLimitUpdateDto();
                            speedLimitUpdateDto.setId(speed_id);
                            speedLimitUpdateDto.setName(speedLimit.getName());
                            speedLimitUpdateDto.setSpeed(speedLimit.getSpeed());
                            speedLimitUpdateDto.setTunnelId(speedLimit.getTunnelId());
                            speedLimitUpdateDto.setTunnelName(speedLimit.getTunnelName());
                            speedLimitService.updateSpeedLimit(speedLimitUpdateDto);
                        }
                    }
                }
            }
        }, "同步限流器 ");
    }

    /**
     * 安全执行操作，捕获异常
     */
    private void safeExecute(Runnable operation, String operationDesc) {
        try {
            operation.run();
        } catch (Exception e) {
            log.info("执行操作失败: {}", operationDesc, e);
        }
    }


}
