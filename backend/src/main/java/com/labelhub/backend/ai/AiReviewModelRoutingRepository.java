package com.labelhub.backend.ai;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AiReviewModelRoutingRepository {

  private static final String SELECT_ROUTING = """
      SELECT
        id,
        fallback_config_id,
        fallback_on_failure,
        verify_with_fallback,
        revision,
        updated_by,
        updated_at
      FROM ai_review_model_routing
      WHERE id = 1
      """;

  private final JdbcTemplate jdbcTemplate;

  public AiReviewModelRoutingRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<RoutingRecord> find() {
    return jdbcTemplate.query(SELECT_ROUTING, this::mapRecord)
        .stream()
        .findFirst();
  }

  public Optional<RoutingRecord> findForUpdate() {
    return jdbcTemplate.query(SELECT_ROUTING + " FOR UPDATE", this::mapRecord)
        .stream()
        .findFirst();
  }

  public int update(
      Long fallbackConfigId,
      boolean fallbackOnFailure,
      boolean verifyWithFallback,
      int expectedRevision,
      long operatorId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_model_routing
        SET fallback_config_id = ?,
            fallback_on_failure = ?,
            verify_with_fallback = ?,
            revision = revision + 1,
            updated_by = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = 1 AND revision = ?
        """,
        fallbackConfigId,
        fallbackOnFailure,
        verifyWithFallback,
        operatorId,
        expectedRevision);
  }

  private RoutingRecord mapRecord(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new RoutingRecord(
        rs.getLong("id"),
        toLong(rs.getObject("fallback_config_id")),
        rs.getBoolean("fallback_on_failure"),
        rs.getBoolean("verify_with_fallback"),
        rs.getInt("revision"),
        toLong(rs.getObject("updated_by")),
        toLocalDateTime(rs.getTimestamp("updated_at")));
  }

  private Long toLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  private LocalDateTime toLocalDateTime(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime();
  }

  public record RoutingRecord(
      long id,
      Long fallbackConfigId,
      boolean fallbackOnFailure,
      boolean verifyWithFallback,
      int revision,
      Long updatedBy,
      LocalDateTime updatedAt) {}
}
