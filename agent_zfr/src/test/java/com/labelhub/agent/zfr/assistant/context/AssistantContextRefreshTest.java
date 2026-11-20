package com.labelhub.agent.zfr.assistant.context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.*;
import com.labelhub.agent.zfr.runtime.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class AssistantContextRefreshTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private AssistantChatRequest request(String owner, String task, String item, String session) {
    return new AssistantChatRequest("1", task, "task", item, "text", "claimed", true, owner, session,
        "check", List.of(), mapper.createObjectNode(), mapper.createArrayNode(),
        mapper.createObjectNode().put("label", "latest unsaved"), mapper.createObjectNode(), List.of("read"));
  }
  @Test void bindsOwnerSessionAssignmentItemAndTaskAndAcceptsOnlyOnce() {
    var bridge = new AssistantContextRefresh();
    var source = new CancellationSource();
    var fresh = request("7", "2", "3", "session");
    var result = bridge.refresh("session", "7", AssignmentSnapshot.from(fresh), query -> {
      for (var wrong : List.of(request("8", "2", "3", "session"), request("7", "other", "3", "session"),
          request("7", "2", "other", "session"), request("7", "2", "3", "other"))) {
        assertThat(bridge.answer(new AssistantContextRefresh.Answer(query.requestId(), wrong))).isFalse();
      }
      assertThat(bridge.answer(new AssistantContextRefresh.Answer(query.requestId(), fresh))).isTrue();
      assertThat(bridge.answer(new AssistantContextRefresh.Answer(query.requestId(), fresh))).isFalse();
    }, source.token());
    assertThat(result.draftAnswer().path("label").asText()).isEqualTo("latest unsaved");
    assertThat(bridge.answer(new AssistantContextRefresh.Answer("expired", fresh))).isFalse();
  }
  @Test void cancellationStopsRefreshAndRemovesPendingSlot() {
    var bridge = new AssistantContextRefresh(); var source = new CancellationSource();
    var fresh = request("7", "2", "3", "session");
    var id = new java.util.concurrent.atomic.AtomicReference<String>();
    assertThatThrownBy(() -> bridge.refresh("session", "7", AssignmentSnapshot.from(fresh), query -> {
      id.set(query.requestId()); source.cancel();
    }, source.token())).isInstanceOf(CancellationException.class);
    assertThat(bridge.answer(new AssistantContextRefresh.Answer(id.get(), fresh))).isFalse();
  }
  @Test void expiredRefreshIsRemovedAndLateAnswerRejected() {
    var bridge = new AssistantContextRefresh(20); var fresh = request("7", "2", "3", "session");
    var id = new java.util.concurrent.atomic.AtomicReference<String>();
    assertThatThrownBy(() -> bridge.refresh("session", "7", AssignmentSnapshot.from(fresh),
        query -> id.set(query.requestId()), new CancellationSource().token()))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("CONTEXT_REFRESH_EXPIRED");
    assertThat(bridge.answer(new AssistantContextRefresh.Answer(id.get(), fresh))).isFalse();
  }

}
