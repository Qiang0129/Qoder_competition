package com.labelhub.agent.zfr.runtime.tool.intercept;

import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** 后置策略只能替换/拦截正文，运行层保留原始失败身份与取消语义。 */
public interface ToolExecutionInterceptor {
  record Before(boolean allowed, String reason) {
    public static Before allow() { return new Before(true, ""); }
    public static Before deny(String reason) {
      if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason is required");
      return new Before(false, reason);
    }
  }
  record After(boolean blocked, List<ContentBlock> content) {
    public After { if (content != null) content = List.copyOf(content); }
    public static After keep() { return new After(false, null); }
    public static After replace(List<ContentBlock> content) { return new After(false, List.copyOf(content)); }
    public static After block() { return new After(true, List.of()); }
  }
  default CompletionStage<Before> before(ToolInvocation invocation) {
    return CompletableFuture.completedFuture(Before.allow());
  }
  default CompletionStage<After> after(ToolInvocation invocation, ToolExecutionResult result) {
    return CompletableFuture.completedFuture(After.keep());
  }
}
