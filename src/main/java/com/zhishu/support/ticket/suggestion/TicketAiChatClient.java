package com.zhishu.support.ticket.suggestion;

import java.util.List;

/** 只返回草稿；出处由服务根据实际提供的片段生成。 */
interface TicketAiChatClient {
    String draft(String query, List<String> excerpts);
}
