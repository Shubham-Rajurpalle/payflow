package com.payforge.auth;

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

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/**
 * Manage API keys. SecurityConfig allows these paths only for a dashboard login
 * (ROLE_DASHBOARD): an API key cannot create or revoke API keys.
 */
@RestController
@RequestMapping("/api/v1/api-keys")
@RequiredArgsConstructor
class ApiKeyController {

	private final ApiKeyService apiKeys;

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	CreatedApiKeyResponse create(@AuthenticationPrincipal MerchantPrincipal principal,
			@Valid @RequestBody CreateApiKeyRequest request) {
		return apiKeys.create(principal.merchantId(), request.name());
	}

	@GetMapping
	List<ApiKeyResponse> list(@AuthenticationPrincipal MerchantPrincipal principal) {
		return apiKeys.list(principal.merchantId());
	}

	@DeleteMapping("/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void revoke(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		apiKeys.revoke(principal.merchantId(), id);
	}

}
