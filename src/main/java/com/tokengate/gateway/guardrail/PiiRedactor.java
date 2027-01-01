package com.tokengate.gateway.guardrail;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class PiiRedactor {

    public static final String REDACTED_EMAIL = "[REDACTED_EMAIL]";
    public static final String REDACTED_PHONE = "[REDACTED_PHONE]";
    public static final String REDACTED_CARD = "[REDACTED_CARD]";
    public static final String REDACTED_KEY = "[REDACTED_KEY]";

    private static final Pattern API_KEY_PATTERN = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9\\-._~+/]+=*"
                    + "|\\b(?:sk-(?:proj-|live-|test-)?[A-Za-z0-9_\\-]{16,})"
                    + "|\\b(?:AIza[0-9A-Za-z_\\-]{30,})"
                    + "|\\b(?:tg_[A-Za-z0-9_\\-]{12,})"
    );

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "\\b[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}\\b"
    );

    private static final Pattern CREDIT_CARD_PATTERN = Pattern.compile(
            "(?<!\\d)(?:\\d[ -]?){12,18}\\d(?!\\d)"
    );

    private static final Pattern PHONE_PATTERN = Pattern.compile(
            "(?<![\\w+])(?:\\+91[\\s\\-]?|91[\\s\\-]+)?[6-9]\\d{4}[\\s\\-]?\\d{5}(?!\\d)"
                    + "|(?<![\\w+])(?:\\+1[\\s\\-.]?)?(?:\\(\\d{3}\\)|\\d{3})[\\s\\-.]\\d{3}[\\s\\-.]\\d{4}(?!\\d)"
                    + "|(?<![\\w+])\\+\\d{1,3}[\\s\\-.]\\d{2,5}[\\s\\-.]?\\d{3,5}[\\s\\-.]?\\d{3,5}(?!\\d)"
    );

    public record RedactionResult(String sanitizedText, boolean redacted, int count) {
    }

    public RedactionResult redact(String input) {
        if (input == null || input.isEmpty()) {
            return new RedactionResult(input == null ? "" : input, false, 0);
        }

        int totalCount = 0;
        String current = input;

        ReplacementOutcome keys = replaceAll(current, API_KEY_PATTERN, REDACTED_KEY);
        current = keys.text();
        totalCount += keys.count();

        ReplacementOutcome emails = replaceAll(current, EMAIL_PATTERN, REDACTED_EMAIL);
        current = emails.text();
        totalCount += emails.count();

        ReplacementOutcome cards = replaceCreditCards(current);
        current = cards.text();
        totalCount += cards.count();

        ReplacementOutcome phones = replaceAll(current, PHONE_PATTERN, REDACTED_PHONE);
        current = phones.text();
        totalCount += phones.count();

        boolean redacted = totalCount > 0;
        if (redacted) {
            log.debug("Redacted {} PII match(es) from request payload", totalCount);
        }
        return new RedactionResult(current, redacted, totalCount);
    }

    private static ReplacementOutcome replaceAll(String input, Pattern pattern, String replacement) {
        Matcher matcher = pattern.matcher(input);
        int count = 0;
        StringBuilder sb = new StringBuilder(input.length());
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            count++;
        }
        if (count == 0) {
            return new ReplacementOutcome(input, 0);
        }
        matcher.appendTail(sb);
        return new ReplacementOutcome(sb.toString(), count);
    }

    private static ReplacementOutcome replaceCreditCards(String input) {
        Matcher matcher = CREDIT_CARD_PATTERN.matcher(input);
        int count = 0;
        StringBuilder sb = new StringBuilder(input.length());
        while (matcher.find()) {
            String candidate = matcher.group();
            String digitsOnly = stripNonDigits(candidate);
            if (digitsOnly.length() >= 13 && digitsOnly.length() <= 19 && passesLuhn(digitsOnly)) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(REDACTED_CARD));
                count++;
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(candidate));
            }
        }
        if (count == 0) {
            return new ReplacementOutcome(input, 0);
        }
        matcher.appendTail(sb);
        return new ReplacementOutcome(sb.toString(), count);
    }

    private static String stripNonDigits(String s) {
        StringBuilder digits = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        return digits.toString();
    }

    static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean doubleDigit = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int digit = digits.charAt(i) - '0';
            if (doubleDigit) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubleDigit = !doubleDigit;
        }
        return sum % 10 == 0;
    }

    private record ReplacementOutcome(String text, int count) {
    }
}
