package com.payforge.fraud;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.audit.Auditable;
import com.payforge.auth.MerchantPrincipal;
import com.payforge.common.error.NotFoundException;
import com.payforge.common.error.ValidationException;
import com.payforge.fraud.FraudRuleStore.StoredAssessment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

/** A merchant sees the platform rules (read-only) and manages its own. */
@RestController
@RequestMapping("/api/v1/fraud")
@RequiredArgsConstructor
class FraudController {

	record CreateRuleRequest(@NotNull RuleType type, @Min(1) Long threshold, @Min(1) @Max(86_400) Integer windowSeconds,
			@Size(min = 4, max = 8) String binPrefix, @Min(1) @Max(200) int score,
			@NotBlank @Size(max = 200) String description) {
	}

	record RuleResponse(UUID id, RuleType type, Long threshold, Integer windowSeconds, String binPrefix, int score,
			boolean enabled, String description, boolean platformRule, Instant createdAt) {

		static RuleResponse from(FraudRule r) {
			return new RuleResponse(r.id(), r.type(), r.threshold(), r.windowSeconds(), r.binPrefix(), r.score(),
					r.enabled(), r.description(), r.merchantId() == null, r.createdAt());
		}

	}

	private final FraudRuleStore store;

	private final FraudService fraud;

	@GetMapping("/rules")
	List<RuleResponse> rules(@AuthenticationPrincipal MerchantPrincipal principal) {
		return store.visibleTo(principal.merchantId()).stream().map(RuleResponse::from).toList();
	}

	@PostMapping("/rules")
	@ResponseStatus(HttpStatus.CREATED)
	@Auditable(value = "FRAUD_RULE_CREATE", resource = "fraud_rule", resourceId = "#result.id()", details = "#request.type() + ' score ' + #request.score()")
	RuleResponse create(@AuthenticationPrincipal MerchantPrincipal principal, @Valid @RequestBody CreateRuleRequest request) {
		// Each type needs its own parameters (the database enforces the same, as a last line of defence).
		switch (request.type()) {
			case AMOUNT_OVER -> require(request.threshold() != null, "threshold (paise) is required for AMOUNT_OVER");
			case CARD_VELOCITY, MERCHANT_VELOCITY -> require(request.threshold() != null && request.windowSeconds() != null,
					"threshold and windowSeconds are required for " + request.type());
			case BIN_BLOCKLIST -> require(request.binPrefix() != null && request.binPrefix().matches("[0-9]{4,8}"),
					"binPrefix of 4 to 8 digits is required for BIN_BLOCKLIST");
		}
		// Keep only the parameters the type uses, so a stray field cannot confuse the rule.
		boolean amount = request.type() == RuleType.AMOUNT_OVER;
		boolean bin = request.type() == RuleType.BIN_BLOCKLIST;
		FraudRule rule = store.create(principal.merchantId(), request.type(), bin ? null : request.threshold(),
				amount || bin ? null : request.windowSeconds(), bin ? request.binPrefix() : null, request.score(),
				request.description());
		return RuleResponse.from(rule);
	}

	@DeleteMapping("/rules/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Auditable(value = "FRAUD_RULE_DELETE", resource = "fraud_rule", resourceId = "#id")
	void delete(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		if (!store.deleteOwn(principal.merchantId(), id)) {
			throw new NotFoundException("Rule");
		}
	}

	/** Why a payment was allowed, challenged or blocked. 404 when no risk signal was recorded for it. */
	@GetMapping("/assessments/{paymentId}")
	StoredAssessment assessment(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID paymentId) {
		return fraud.assessmentOf(principal.merchantId(), paymentId).orElseThrow(() -> new NotFoundException("Risk assessment"));
	}

	private static void require(boolean ok, String message) {
		if (!ok) {
			throw new ValidationException("invalid_rule", message);
		}
	}

}
