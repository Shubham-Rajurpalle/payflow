package com.payforge.audit;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * Writes and reads audit rows.
 *
 * {@code REQUIRES_NEW}: the row is written in a transaction of its OWN, committed immediately, independent of any
 * transaction the audited method was in. So a business operation that fails and rolls back still leaves its
 * FAILURE row: exactly the case an audit log exists for. (With the default REQUIRED the audit row would join the
 * business transaction and be rolled back with it.)
 *
 * It is a separate bean from the aspect on purpose: {@code @Transactional} works through a proxy, so it only
 * applies when called from ANOTHER bean.
 */
@Service
@RequiredArgsConstructor
public class AuditWriter {

	private final JdbcTemplate jdbc;

	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void write(AuditEntry entry) {
		jdbc.update("""
				INSERT INTO audit_logs (merchant_id, actor_type, actor_id, action, resource_type, resource_id, outcome,
				                        error_code, ip, details)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""", entry.merchantId(), entry.actorType(), entry.actorId(), entry.action(), entry.resourceType(),
				entry.resourceId(), entry.outcome(), entry.errorCode(), entry.ip(), entry.details());
	}

	@Transactional(readOnly = true)
	public List<AuditEntry> recent(UUID merchantId, String action, int limit) {
		String sql = "SELECT * FROM audit_logs WHERE merchant_id = ?" + (action == null ? "" : " AND action = ?")
				+ " ORDER BY id DESC LIMIT ?";
		Object[] args = action == null ? new Object[] { merchantId, limit } : new Object[] { merchantId, action, limit };
		return jdbc.query(sql, (rs, n) -> new AuditEntry(rs.getObject("id", UUID.class),
				rs.getTimestamp("occurred_at").toInstant(), rs.getObject("merchant_id", UUID.class),
				rs.getString("actor_type"), rs.getObject("actor_id", UUID.class), rs.getString("action"),
				rs.getString("resource_type"), rs.getString("resource_id"), rs.getString("outcome"),
				rs.getString("error_code"), rs.getString("ip"), rs.getString("details")), args);
	}

}
