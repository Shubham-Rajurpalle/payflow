package com.payforge.merchant;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/merchants")
@RequiredArgsConstructor
class MerchantController {

	private final MerchantService merchants;

	/**
	 * "Who am I?" There is no /merchants/{id}: the id always comes from the verified
	 * token, never from the URL, so one merchant cannot ask for another by changing a number.
	 */
	@GetMapping("/me")
	MerchantResponse me(@AuthenticationPrincipal MerchantPrincipal principal) {
		return merchants.get(principal.merchantId());
	}

}
