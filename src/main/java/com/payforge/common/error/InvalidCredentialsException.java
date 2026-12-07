package com.payforge.common.error;

/**
 * A login, refresh or API-key check failed. Maps to HTTP 401.
 *
 * The message is deliberately vague ("email or password is incorrect"): saying which
 * of the two was wrong would let an attacker test which e-mails have an account.
 */
public class InvalidCredentialsException extends DomainException {

	public InvalidCredentialsException(String message) {
		super("invalid_credentials", message);
	}

}
