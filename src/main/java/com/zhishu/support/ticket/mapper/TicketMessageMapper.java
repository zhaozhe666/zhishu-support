package com.zhishu.support.ticket.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhishu.support.ticket.entity.TicketMessage;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface TicketMessageMapper extends BaseMapper<TicketMessage> {

    default List<TicketMessage> findByTicketId(long ticketId) {
        return selectList(new LambdaQueryWrapper<TicketMessage>()
                .eq(TicketMessage::getTicketId, ticketId)
                .orderByAsc(TicketMessage::getCreatedAt, TicketMessage::getId));
    }
}
