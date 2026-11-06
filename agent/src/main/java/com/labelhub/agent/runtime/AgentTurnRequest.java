package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一次 Agent Turn 的输入。
 *
 * @param model 模型端点与凭证
 * @param systemPrompt 系统提示词，可为 null（此时不发送 instructions）
 * @param userPrompt 用户提示词，必填
 * @param outputSchema 结构化输出的 JSON Schema，可为 null（表示不约束输出结构）
 * @param strictOutputSchema 是否以 strict 模式约束输出
 * @param outputSchemaName 结构化输出的 schema 名称
 * @param maxTurns 允许的最大轮次，最小版本只支持 1
 */
public record AgentTurnRequest(
    ModelConfig model,
    String systemPrompt,
    String userPrompt,
    JsonNode outputSchema,
    boolean strictOutputSchema,
    String outputSchemaName,
    int maxTurns) {

  public static AgentTurnRequest singleTurn(
      ModelConfig model, String userPrompt, JsonNode outputSchema, String outputSchemaName) {
    return new AgentTurnRequest(model, null, userPrompt, outputSchema, true, outputSchemaName, 1);
  }
}
