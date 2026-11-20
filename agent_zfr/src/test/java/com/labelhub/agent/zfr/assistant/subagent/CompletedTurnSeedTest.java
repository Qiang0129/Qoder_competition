package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class CompletedTurnSeedTest {
  private Message.User user(String text) { return new Message.User(text, List.of(new TextBlock(text)), new MessageSource.User()); }
  @Test void onlyCopiesCompletedVisibleDiscussionAndDoesNotClaimInheritedTokens() {
    var session = new SessionLog("parent");
    session.append(new SessionEventData.SystemMessage(new Message.System("system", List.of(new TextBlock("secret permissions")), new MessageSource.SystemPrompt())));
    session.append(new SessionEventData.TurnStart(1));
    session.append(new SessionEventData.UserMessage(user("completed question")));
    session.append(new SessionEventData.TurnEnd(1, new TurnEndReason.Completed()));
    session.append(new SessionEventData.TurnStart(2));
    session.append(new SessionEventData.UserMessage(user("current incomplete request")));
    session.append(new SessionEventData.InboxQueued(user("unclaimed")));
    var seed = CompletedTurnSeed.capture(session);
    assertThat(seed.throughSeq()).isEqualTo(3);
    assertThat(seed.text()).contains("completed question").doesNotContain("secret permissions", "current incomplete", "unclaimed");
    assertThat(SessionTokenUsage.read(session).total().calls()).isZero();
  }
  @Test void firstTurnHasNoInheritedHistory() {
    var session = new SessionLog("parent");
    session.append(new SessionEventData.TurnStart(1));
    session.append(new SessionEventData.UserMessage(user("unfinished")));
    assertThat(CompletedTurnSeed.capture(session).text()).isEmpty();
  }
  @Test void forkUsesPrunedVisibleTextInsteadOfRestoringLargeToolBody() {
    var session = new SessionLog("parent");
    session.append(new SessionEventData.TurnStart(1));
    int index = session.size();
    session.append(new SessionEventData.ToolResult(1, 1, new Message.ToolResult("tool", List.of(new TextBlock("private large body".repeat(100))),
        new MessageSource.Tool("read"), "call", false)));
    session.append(new SessionEventData.TurnEnd(1, new TurnEndReason.Completed()));
    assertThat(session.pruneToolResult(index, "pruned preview")).isTrue();
    assertThat(CompletedTurnSeed.capture(session).text()).contains("pruned preview").doesNotContain("private large body");
  }

}
