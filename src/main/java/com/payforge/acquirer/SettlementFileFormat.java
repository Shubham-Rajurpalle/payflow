package com.payforge.acquirer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The bank's daily settlement file: what it actually paid out. This class is the CONTRACT between the bank (which
 * writes the file) and us (which reads it), so both sides use the same code.
 *
 * <pre>
 * reference,acquirer_ref,amount_paise,fee_paise,net_paise
 * capture:0192...,fake_cap_1a2b,50000,1000,49000
 * #TRAILER,1,50000
 * </pre>
 *
 * The trailer line (row count and total amount) lets a reader notice a file that was cut off in transit: a partly
 * downloaded file must be rejected, never half-applied.
 */
public final class SettlementFileFormat {

	public static final String HEADER = "reference,acquirer_ref,amount_paise,fee_paise,net_paise";

	/** One line of the file. {@code net = amount - fee}. */
	public record Row(String reference, String acquirerRef, long amountPaise, long feePaise, long netPaise) {
	}

	/** The file does not follow the format (wrong header, bad number, duplicate reference, trailer mismatch). */
	public static class InvalidFileException extends RuntimeException {

		public InvalidFileException(String message) {
			super(message);
		}

	}

	private SettlementFileFormat() {
	}

	public static String write(List<Row> rows) {
		StringBuilder out = new StringBuilder(HEADER).append('\n');
		long total = 0;
		for (Row row : rows) {
			out.append(row.reference()).append(',').append(row.acquirerRef()).append(',').append(row.amountPaise())
				.append(',').append(row.feePaise()).append(',').append(row.netPaise()).append('\n');
			total += row.amountPaise();
		}
		return out.append("#TRAILER,").append(rows.size()).append(',').append(total).append('\n').toString();
	}

	/** @throws InvalidFileException when anything is off: the whole file is refused, nothing is applied */
	public static List<Row> parse(String text) {
		String[] lines = text.strip().split("\\R");
		if (lines.length < 2 || !HEADER.equals(lines[0])) {
			throw new InvalidFileException("Missing or unexpected header line");
		}
		String[] trailer = lines[lines.length - 1].split(",");
		if (trailer.length != 3 || !"#TRAILER".equals(trailer[0])) {
			throw new InvalidFileException("Missing trailer line: the file may be cut off");
		}
		List<Row> rows = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		long total = 0;
		for (int i = 1; i < lines.length - 1; i++) {
			String[] f = lines[i].split(",");
			if (f.length != 5 || f[0].isBlank()) {
				throw new InvalidFileException("Line " + (i + 1) + " does not have 5 fields");
			}
			try {
				Row row = new Row(f[0], f[1], Long.parseLong(f[2]), Long.parseLong(f[3]), Long.parseLong(f[4]));
				if (row.amountPaise() <= 0 || row.feePaise() < 0 || row.netPaise() != row.amountPaise() - row.feePaise()) {
					throw new InvalidFileException("Line " + (i + 1) + ": amounts are inconsistent (net must be amount minus fee)");
				}
				if (!seen.add(row.reference())) {
					throw new InvalidFileException("Line " + (i + 1) + ": reference appears twice");
				}
				rows.add(row);
				total += row.amountPaise();
			}
			catch (NumberFormatException ex) {
				throw new InvalidFileException("Line " + (i + 1) + ": an amount is not a number");
			}
		}
		try {
			if (Integer.parseInt(trailer[1]) != rows.size() || Long.parseLong(trailer[2]) != total) {
				throw new InvalidFileException("Trailer says " + trailer[1] + " rows / " + trailer[2]
						+ " paise but the file holds " + rows.size() + " rows / " + total + " paise");
			}
		}
		catch (NumberFormatException ex) {
			throw new InvalidFileException("The trailer line is not valid");
		}
		return rows;
	}

}
