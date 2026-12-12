package com.payforge.acquirer;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Where the daily settlement file comes from. A real bank delivers it by SFTP or an API; here the pretend bank
 * writes it. Empty means "no file for that day (yet)".
 */
public interface SettlementFeed {

	Optional<String> fileFor(LocalDate day);

}
