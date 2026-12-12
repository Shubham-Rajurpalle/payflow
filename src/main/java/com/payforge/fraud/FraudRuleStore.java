package com.payforge.fraud;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** Plain SQL: a handful of small rows, no object graph, no need for an entity. */
@Repository
@RequiredArgsConstructor
class FraudRuleStore {

	private static final RowMapper<FraudRule> MAPPER = FraudRuleStore::map;

	private final JdbcTemplate jdbc;

	/** The rules for this merchant: its own plus the platform-wide ones. */
	List<FraudRule> activeFor(UUID merchantId) {
		return jdbc.query("""
				SELECT * FROM fraud_rules
				WHERE enabled AND (merchant_id IS NULL OR merchant_id = ?)
				ORDER BY created_at, id
				""", MAPPER, merchantId);
	}

	List<FraudRule> visibleTo(UUID merchantId) {
		return jdbc.query("""
				SELECT * FROM fraud_rules
				WHERE merchant_id IS NULL OR merchant_id = ?
				ORDER BY created_at, id
				""", MAPPER, merchantId);
	}

	FraudRule create(UUID merchantId, RuleType type, Long threshold, Integer windowSeconds, String binPrefix, int score,
			String description) {
		return jdbc.queryForObject("""
				INSERT INTO fraud_rules (merchant_id, rule_type, threshold, window_seconds, bin_prefix, score, description)
				VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *
				""", MAPPER, merchantId, type.name(), threshold, windowSeconds, binPrefix, score, description);
	}

	/** Only the merchant's OWN rules can be removed; the platform's (merchant_id NULL) never match. */
	boolean deleteOwn(UUID merchantId, UUID ruleId) {
		return jdbc.update("DELETE FROM fraud_rules WHERE id = ? AND merchant_id = ?", ruleId, merchantId) == 1;
	}

	void saveAssessment(UUID paymentId, UUID merchantId, RiskAssessment assessment) {
		jdbc.update("""
				INSERT INTO fraud_assessments (payment_id, merchant_id, score, decision, reasons)
				VALUES (?, ?, ?, ?, ?)
				""", paymentId, merchantId, assessment.score(), assessment.decision().name(),
				String.join("\n", assessment.reasons()));
	}

	Optional<StoredAssessment> findAssessment(UUID merchantId, UUID paymentId) {
		return jdbc.query("""
				SELECT payment_id, score, decision, reasons, created_at FROM fraud_assessments
				WHERE payment_id = ? AND merchant_id = ?
				""", (rs, n) -> new StoredAssessment(rs.getObject("payment_id", UUID.class), rs.getInt("score"),
				Decision.valueOf(rs.getString("decision")), List.of(rs.getString("reasons").split("\n")),
				rs.getTimestamp("created_at").toInstant()), paymentId, merchantId).stream().findFirst();
	}

	record StoredAssessment(UUID paymentId, int score, Decision decision, List<String> reasons, Instant createdAt) {
	}

	private static FraudRule map(ResultSet rs, int rowNum) throws SQLException {
		return new FraudRule(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
				RuleType.valueOf(rs.getString("rule_type")), (Long) rs.getObject("threshold"),
				(Integer) rs.getObject("window_seconds"), rs.getString("bin_prefix"), rs.getInt("score"),
				rs.getBoolean("enabled"), rs.getString("description"), rs.getTimestamp("created_at").toInstant());
	}

}
