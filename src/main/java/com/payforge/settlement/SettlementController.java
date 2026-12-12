package com.payforge.settlement;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.acquirer.FakeSettlementFeed;
import com.payforge.auth.MerchantPrincipal;
import com.payforge.settlement.SettlementReconciler.BatchResult;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;

/** A merchant's view of its payouts. Only its own records: other merchants' (and unknown ones) are never shown. */
@RestController
@RequestMapping("/api/v1/settlements")
@RequiredArgsConstructor
class SettlementController {

	private final SettlementService settlements;

	@GetMapping("/report")
	SettlementService.Report report(@AuthenticationPrincipal MerchantPrincipal principal) {
		return settlements.report(principal.merchantId());
	}

	@GetMapping("/records")
	List<SettlementRecord> records(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(required = false) SettlementStatus status,
			@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
		return settlements.records(principal.merchantId(), status, limit);
	}

	/**
	 * Dev and demo only: "run tonight's job now". The pretend bank writes today's file from the captures it performed
	 * today and we reconcile it, so the whole flow can be watched without waiting for 02:00. Not registered in prod.
	 */
	@Profile({ "dev", "demo" })
	@RestController
	@RequestMapping("/api/v1/dev/settlement")
	@RequiredArgsConstructor
	static class Simulator {

		record RunRequest(Boolean anomalies) {
		}

		private final FakeSettlementFeed feed;

		private final SettlementReconciler reconciler;

		private final Clock clock;

		@PostMapping("/run")
		BatchResult run(@RequestBody(required = false) RunRequest request) {
			LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
			boolean anomalies = request == null || request.anomalies() == null || request.anomalies();
			return reconciler.reconcile(feed.fileFor(today, anomalies), today);
		}

	}

}
