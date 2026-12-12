package com.payforge.threeds;

import java.time.Instant;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.payment.PaymentStatus;
import com.payforge.threeds.ThreeDsService.Info;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

/**
 * The page the CUSTOMER sees (their bank's "enter the code" screen). No merchant credentials here: the customer
 * has none. The 128-bit token in the URL is the only credential, and the code is limited to a few attempts.
 */
@RestController
@RequestMapping("/api/v1/3ds")
@RequiredArgsConstructor
class ThreeDsController {

	record ChallengeView(String status, long amountPaise, String currency, String cardLast4, Instant expiresAt,
			int attemptsLeft, String hint) {
	}

	record CodeRequest(@NotBlank @Size(max = 12) String code) {
	}

	record CompletionResponse(String status, int attemptsLeft, PaymentStatus paymentStatus) {
	}

	private final ThreeDsService sessions;

	private final ChallengeCoordinator coordinator;

	private final ThreeDsProperties properties;

	@GetMapping("/{token}")
	ChallengeView view(@PathVariable String token) {
		Info info = sessions.info(token);
		return new ChallengeView(info.status(), info.amountPaise(), info.currency(), info.cardLast4(), info.expiresAt(),
				info.attemptsLeft(), properties.showHint() ? "Demo issuer: the correct code is " + FakeIssuer.CORRECT_CODE : null);
	}

	@PostMapping("/{token}/complete")
	CompletionResponse complete(@PathVariable String token, @Valid @RequestBody CodeRequest request) {
		ChallengeCoordinator.Completion c = coordinator.complete(token, request.code());
		return new CompletionResponse(c.status(), c.attemptsLeft(), c.paymentStatus());
	}

}
