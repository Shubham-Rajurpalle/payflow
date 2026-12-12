package com.payforge.live;

import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.payforge.auth.MerchantPrincipal;

import lombok.RequiredArgsConstructor;

/**
 * A one-way stream of "your payments changed" messages (Server-Sent Events). The caller is authenticated by the usual
 * bearer header (the dashboard reads the stream with fetch, since the browser's EventSource cannot send that header)
 * and receives only its own merchant's events.
 */
@RestController
@RequestMapping("/api/v1/live")
@RequiredArgsConstructor
class LiveController {

	private final LiveHub hub;

	@GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	SseEmitter stream(@AuthenticationPrincipal MerchantPrincipal principal) {
		return hub.register(principal.merchantId());
	}

}
