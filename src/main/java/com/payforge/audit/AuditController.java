package com.payforge.audit;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;

/** A merchant reads the audit trail of its OWN account, newest first. */
@RestController
@RequestMapping("/api/v1/audit-logs")
@RequiredArgsConstructor
class AuditController {

	private final AuditWriter audit;

	@GetMapping
	List<AuditEntry> list(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(required = false) String action,
			@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
		return audit.recent(principal.merchantId(), action, limit);
	}

}
