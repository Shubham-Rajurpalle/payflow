package com.payforge.auth;

/** What a successful signup, login or refresh hands back, before it becomes JSON. */
record TokenPair(String accessToken, long expiresInSeconds, String refreshToken) {

	@Override
	public String toString() {
		return "TokenPair[***]";
	}

}
