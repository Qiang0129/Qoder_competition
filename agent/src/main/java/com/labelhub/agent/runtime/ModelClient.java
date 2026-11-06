package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 模型传输层抽象：一次请求对应一次原始响应。
 *
 * <p>实现只负责协议细节（URL 拼接、请求体、鉴权头、错误码映射），不做业务解析。
 */
public interface ModelClient {

  JsonNode complete(AgentTurnRequest request);
}
