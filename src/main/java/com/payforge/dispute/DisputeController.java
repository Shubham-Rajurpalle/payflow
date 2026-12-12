package com.payforge.dispute;

import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

/** A merchant's disputes: see them, answer them before the deadline. */
@RestController
@RequestMapping("/api/v1/disputes")
@RequiredArgsConstructor
class DisputeController {

	record EvidenceRequest(@NotBlank @Size(max = 5000) String evidence) {
	}

	private final DisputeService disputes;

	@GetMapping
	List<Dispute> list(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(required = false) DisputeStatus status,
			@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
		return disputes.list(principal.merchantId(), status, limit);
	}

	@GetMapping("/{id}")
	Dispute get(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return disputes.get(principal.merchantId(), id);
	}

	@PostMapping("/{id}/evidence")
	Dispute submitEvidence(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id,
			@Valid @RequestBody EvidenceRequest request) {
		return disputes.submitEvidence(principal.merchantId(), id, request.evidence());
	}

	/**
	 * Dev, test and demo only (never prod): plays the bank. The real bank's channel is a signed webhook to us (not built: there is no real
	 * bank); this pretend one lets a merchant open and decide disputes on its OWN payments to see the whole flow.
	 */
	@Profile({ "dev", "test", "demo" })
	@RestController
	@RequestMapping("/api/v1/dev/disputes")
	@RequiredArgsConstructor
	static class Simulator {

		record OpenRequest(@NotNull UUID paymentId, @NotNull DisputeReason reason, Long amountPaise) {
		}

		record DecideRequest(@NotNull Outcome outcome) {
		}

		enum Outcome {
			WON, LOST
		}

		private final DisputeService disputes;

		@PostMapping("/open")
		Dispute open(@AuthenticationPrincipal MerchantPrincipal principal, @Valid @RequestBody OpenRequest request) {
			return disputes.openFromAcquirer(new DisputeNotification("dp_" + UUID.randomUUID(), request.paymentId(),
					request.amountPaise(), request.reason()), principal.merchantId());
		}

		@PostMapping("/{id}/decide")
		Dispute decide(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id,
				@Valid @RequestBody DecideRequest request) {
			return disputes.decide(id, request.outcome() == Outcome.WON, principal.merchantId());
		}

	}

}
