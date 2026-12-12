package com.payforge.webhook;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;

import org.springframework.stereotype.Component;

import com.payforge.common.error.ValidationException;

/**
 * SSRF protection (known issue 7). A webhook URL is chosen by the merchant and our server
 * makes the request, so without a guard a merchant could point it at
 * <code>http://169.254.169.254/</code> (cloud metadata: credentials), <code>http://localhost:5432</code>,
 * or an internal admin service, and read or trigger things only our network can reach.
 *
 * Rules:
 * <ul>
 * <li>https only (http only where explicitly allowed for dev/tests); no user:password in the URL.</li>
 * <li>The host is RESOLVED and EVERY address it resolves to is checked. Checking the text of the
 * URL is not enough: <code>evil.example.com</code> can have an A record of 10.0.0.5, and
 * <code>http://2130706433</code> or <code>http://0x7f.1</code> are the number forms of 127.0.0.1.</li>
 * <li>Blocked: loopback, "any" 0.0.0.0, link-local (169.254/16, fe80::/10, includes metadata), private
 * (10/8, 172.16/12, 192.168/16, fc00::/7), CGNAT 100.64/10, multicast, benchmark/reserved ranges,
 * and IPv6 forms that embed an IPv4 (::ffff:a.b.c.d, 64:ff9b::/96).</li>
 * <li>Checked at registration AND again right before each send, because DNS can change later
 * ("DNS rebinding").</li>
 * <li>No redirects are followed (a 302 to http://169.254.169.254 would bypass everything).</li>
 * </ul>
 *
 * Known limit: the HTTP client resolves the name itself, so a hostile DNS server can still answer
 * differently between our check and its lookup (a few milliseconds). The airtight fix is to
 * connect to the checked IP directly; documented in the learning note.
 */
@Component
public class UrlGuard {

	private final WebhookProperties properties;

	UrlGuard(WebhookProperties properties) {
		this.properties = properties;
	}

	/** Validates a URL a merchant typed. Throws ValidationException(webhook_url_invalid). */
	public URI validate(String url) {
		URI uri = parse(url);
		checkAddresses(uri);
		return uri;
	}

	/** Same checks, for the moment of sending. Returns the URI to call. */
	URI recheck(String url) {
		return validate(url);
	}

	private URI parse(String url) {
		if (url == null || url.isBlank() || url.length() > 2048) {
			throw invalid("The URL is missing or too long.");
		}
		URI uri;
		try {
			uri = new URI(url.trim());
		}
		catch (URISyntaxException ex) {
			throw invalid("The URL is not valid.");
		}
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		boolean schemeOk = scheme.equals("https") || (scheme.equals("http") && properties.allowInsecureHttp());
		if (!schemeOk) {
			throw invalid(properties.allowInsecureHttp() ? "Only http and https URLs are allowed."
					: "Only https URLs are allowed.");
		}
		if (uri.getHost() == null || uri.getHost().isBlank()) {
			throw invalid("The URL needs a host name.");
		}
		if (uri.getUserInfo() != null) {
			throw invalid("The URL must not contain a user name or password.");
		}
		return uri;
	}

	private void checkAddresses(URI uri) {
		InetAddress[] addresses;
		try {
			addresses = InetAddress.getAllByName(uri.getHost());
		}
		catch (UnknownHostException ex) {
			throw invalid("The host name could not be resolved.");
		}
		for (InetAddress address : addresses) {
			if (isForbidden(address, properties.allowLoopback())) {
				// Same message for every blocked kind: do not tell an attacker what exists inside.
				throw invalid("This address is not allowed: webhooks must go to a public internet host.");
			}
		}
	}

	static boolean isForbidden(InetAddress address, boolean allowLoopback) {
		if (address.isLoopbackAddress()) {
			return !allowLoopback;
		}
		if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
				|| address.isMulticastAddress()) {
			return true;
		}
		byte[] b = address.getAddress();
		if (b.length == 4) {
			return forbiddenV4(b);
		}
		// IPv6
		int first = b[0] & 0xff;
		if ((first & 0xfe) == 0xfc) { // fc00::/7 unique local
			return true;
		}
		// ::ffff:a.b.c.d (IPv4-mapped) and 64:ff9b::/96 (NAT64) carry an IPv4 address in the last 4 bytes.
		boolean mapped = isZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
		boolean nat64 = b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
				&& isZero(b, 4, 12);
		boolean compatible = isZero(b, 0, 12); // ::a.b.c.d (deprecated)
		if (mapped || nat64 || compatible) {
			byte[] v4 = new byte[] { b[12], b[13], b[14], b[15] };
			if (v4[0] == 127 && allowLoopback && !compatible) {
				return false;
			}
			return forbiddenV4(v4) || v4[0] == 127;
		}
		return false;
	}

	private static boolean forbiddenV4(byte[] b) {
		int a = b[0] & 0xff;
		int c = b[1] & 0xff;
		return a == 0 // 0.0.0.0/8
				|| (a == 100 && c >= 64 && c <= 127) // 100.64.0.0/10 carrier-grade NAT
				|| (a == 192 && c == 0 && (b[2] & 0xff) == 0) // 192.0.0.0/24
				|| (a == 198 && (c == 18 || c == 19)) // 198.18.0.0/15 benchmarking
				|| a >= 240; // reserved + broadcast
	}

	private static boolean isZero(byte[] b, int from, int to) {
		for (int i = from; i < to; i++) {
			if (b[i] != 0) {
				return false;
			}
		}
		return true;
	}

	private static ValidationException invalid(String message) {
		return new ValidationException("webhook_url_invalid", message);
	}

}
