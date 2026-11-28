package com.zhishu.support.ticket.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.ticket.entity.TicketHistory;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface TicketHistoryMapper extends BaseMapper<TicketHistory> {

    default List<TicketHistory> findByTicketId(long ticketId) {
        return selectList(new LambdaQueryWrapper<TicketHistory>()
                .eq(TicketHistory::getTicketId, ticketId)
                .orderByAsc(TicketHistory::getCreatedAt, TicketHistory::getId));
    }
}
