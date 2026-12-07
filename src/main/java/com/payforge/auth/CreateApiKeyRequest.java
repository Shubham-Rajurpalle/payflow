package com.payforge.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** A label so the merchant can tell keys apart ("production server", "staging"). */
record CreateApiKeyRequest(@NotBlank @Size(max = 100) String name) {
}
