package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiReviewFieldIssueResponseTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void parsesValidIssuesAndNormalizesSeverity() throws Exception {
    var node = MAPPER.readTree("""
        [
          {"fieldName":"text_1","fieldLabel":"标题","severity":"HIGH","issueType":"MISSING",
           "message":"缺少内容","suggestion":"补充","evidence":"schema.required"},
          {"fieldName":"","severity":"low","issueType":"x","message":"空字段"},
          {"fieldName":"text_2","severity":"bad","issueType":"x","message":"问题"}
        ]
        """);

    List<AiReviewFieldIssueResponse> issues = AiReviewFieldIssueResponse.fromJson(node);

    assertThat(issues).hasSize(2);
    assertThat(issues.get(0).fieldLabel()).isEqualTo("标题");
    assertThat(issues.get(0).severity()).isEqualTo("high");
    assertThat(issues.get(1).severity()).isEqualTo("medium");
  }

  @Test
  void returnsEmptyForNullOrNonArray() throws Exception {
    assertThat(AiReviewFieldIssueResponse.fromJson(null)).isEmpty();
    assertThat(AiReviewFieldIssueResponse.fromJson(MAPPER.readTree("{}"))).isEmpty();
  }
}
