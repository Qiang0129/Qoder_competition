package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.JsonNode;
/** 浏览器只提供未保存草稿；身份、字段、题目与权限由后端重新生成。 */
public record AssistantContextRefreshRequest(String requestId, String sessionKey,
    long assignmentId, JsonNode draftAnswer, String schemaDigest) {}
