package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一次 Agent Turn 的结果。
 *
 * @param text 从模型原始响应中提取出的最终文本输出
 * @param rawResponse 模型原始响应，供上层做业务解析与留痕
 * @param usage token 用量
 * @param latencyMs 本次 Turn 的耗时
 * @param turns 实际执行轮次
 */
public record AgentTurnResult(
    String text, JsonNode rawResponse, AgentUsage usage, long latencyMs, int turns) {}
