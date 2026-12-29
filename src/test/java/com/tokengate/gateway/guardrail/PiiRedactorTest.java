package com.tokengate.gateway.guardrail;

import com.tokengate.gateway.guardrail.PiiRedactor.RedactionResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiiRedactorTest {

    private final PiiRedactor redactor = new PiiRedactor();

    @Test
    void redactsEmailAddresses() {
        RedactionResult result = redactor.redact("Contact alice.smith@example.com for access.");
        assertTrue(result.redacted());
        assertEquals(1, result.count());
        assertEquals("Contact [REDACTED_EMAIL] for access.", result.sanitizedText());
    }

    @Test
    void redactsPhoneNumbersUsIndiaInternational() {
        String input = "US: (415) 555-2671, India: +91 98765 43210, Intl: +44 20 7946 0958";
        RedactionResult result = redactor.redact(input);
        assertTrue(result.redacted());
        assertEquals(3, result.count());
        assertEquals(
                "US: [REDACTED_PHONE], India: [REDACTED_PHONE], Intl: [REDACTED_PHONE]",
                result.sanitizedText()
        );
    }

    @Test
    void redactsValidLuhnCreditCardAndIgnoresInvalidNumber() {
        String validCard = "4111-1111-1111-1111";
        String notACard = "1234-5678-9012-3456";
        RedactionResult result = redactor.redact("Card " + validCard + " vs ref " + notACard);
        assertTrue(result.redacted());
        assertEquals(1, result.count());
        assertEquals("Card [REDACTED_CARD] vs ref " + notACard, result.sanitizedText());
    }

    @Test
    void redactsApiKeysAndBearerTokens() {
        String input = "Use sk-proj-1234567890abcdefghij, AIzaSyD1234567890123456789012345678901, tg_abcdef123456, or Bearer eyJhbGciOiJIUzI1NiJ9.abc";
        RedactionResult result = redactor.redact(input);
        assertTrue(result.redacted());
        assertEquals(4, result.count());
        assertEquals(
                "Use [REDACTED_KEY], [REDACTED_KEY], [REDACTED_KEY], or [REDACTED_KEY]",
                result.sanitizedText()
        );
    }

    @Test
    void leavesCleanPromptUntouched() {
        String input = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"Explain reactive streams\"}]}";
        RedactionResult result = redactor.redact(input);
        assertFalse(result.redacted());
        assertEquals(0, result.count());
        assertEquals(input, result.sanitizedText());
    }

    @Test
    void redactsMultipleMatchesInSinglePrompt() {
        String input = "Email a@b.com and c@d.org, key sk-1234567890abcdef1234, card 4242 4242 4242 4242, phone +1-415-555-0199";
        RedactionResult result = redactor.redact(input);
        assertTrue(result.redacted());
        assertEquals(5, result.count());
        assertEquals(
                "Email [REDACTED_EMAIL] and [REDACTED_EMAIL], key [REDACTED_KEY], card [REDACTED_CARD], phone [REDACTED_PHONE]",
                result.sanitizedText()
        );
    }
}
