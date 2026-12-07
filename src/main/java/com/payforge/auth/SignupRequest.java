package com.payforge.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * JSON body of POST /auth/signup. A record: immutable, no boilerplate. The constraint
 * annotations are checked when the controller parameter is marked @Valid; a failure
 * becomes a 400 listing each bad field before any of our code runs.
 */
record SignupRequest(@NotBlank @Email @Size(max = 254) String email,
		// 10+ characters: length beats "must contain a symbol" rules (NIST 800-63B).
		// 72 is BCrypt's input limit.
		@NotBlank @Size(min = 10, max = 72) String password, @NotBlank @Size(max = 200) String businessName) {

	// Keep the password out of any log line that prints this object.
	@Override
	public String toString() {
		return "SignupRequest[email=" + email + ", businessName=" + businessName + "]";
	}

}
