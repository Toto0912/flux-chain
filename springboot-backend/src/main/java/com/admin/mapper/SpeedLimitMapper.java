package com.admin.mapper;

import com.admin.entity.SpeedLimit;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author QAQ
 * @since 2025-06-04
 */
public interface SpeedLimitMapper extends BaseMapper<SpeedLimit> {
    default SpeedLimit forTunnel(Integer id, long tunnelId) {
        SpeedLimit limit = selectById(id);
        return limit != null && java.util.Objects.equals(limit.getTunnelId(), tunnelId) ? limit : null;
    }

}
