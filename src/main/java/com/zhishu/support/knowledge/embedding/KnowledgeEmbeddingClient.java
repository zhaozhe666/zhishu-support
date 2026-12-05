package com.zhishu.support.knowledge.embedding;

import java.time.Duration;
import java.util.List;

/** 调用方传入同一模型；按输入顺序返回向量。用于替换传输层而不改变导入或召回流程。 */
public interface KnowledgeEmbeddingClient {

    /** timeout 是本批请求的上限，可小于配置的单批超时。 */
    List<float[]> embed(String model, List<String> inputs, Duration timeout);

    /** 客户问题走可取消的传输；文档导入和内部建议继续使用原有入口。 */
    default List<float[]> embedForCustomer(String model, List<String> inputs, Duration timeout) {
        return embed(model, inputs, timeout);
    }

    /** 在读取查询缓存前复核模型可用性；真实传输不得因缓存命中绕过缺失凭据。 */
    default void requireCustomerAvailable() {
    }
}
