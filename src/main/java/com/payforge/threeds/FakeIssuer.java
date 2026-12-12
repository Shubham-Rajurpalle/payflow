package com.payforge.threeds;

/**
 * The cardholder's bank, pretending. A real issuer sends an SMS or app prompt and checks what the cardholder
 * types; here one fixed code is "correct". This class is the only place that knows it.
 */
final class FakeIssuer {

	static final String CORRECT_CODE = "123456";

	private FakeIssuer() {
	}

	static boolean accepts(String code) {
		return CORRECT_CODE.equals(code);
	}

}
