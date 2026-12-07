package com.payforge.common.error;

/**
 * The request is valid on its own but collides with something that already exists,
 * for example signing up with an e-mail that is taken. Maps to HTTP 409.
 */
public class ConflictException extends DomainException {

	public ConflictException(String code, String message) {
		super(code, message);
	}

}
