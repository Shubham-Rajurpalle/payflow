package com.payforge.auth;

/**
 * The shape OAuth 2 clients expect (RFC 6749 section 5.1), in camelCase like the rest of this API.
 *
 * @param expiresIn seconds until the access token expires
 */
record TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken) {

	static TokenResponse from(TokenPair tokens) {
		return new TokenResponse(tokens.accessToken(), "Bearer", tokens.expiresInSeconds(), tokens.refreshToken());
	}

	@Override
	public String toString() {
		return "TokenResponse[***]";
	}

}
