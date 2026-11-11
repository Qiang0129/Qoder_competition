package com.labelhub.backend.annotation;

import java.util.List;

public record AssistantAskRequest(
    String question,
    List<AssistantMessageRequest> history,
    // sessionKey 为空时后端使用该标注员的当前会话。
    String sessionKey) {}
