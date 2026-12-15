package com.dashboard.api;

import com.dashboard.api.query.PayloadDecryptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PayloadDecryptorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_SECRET = "test-rotation-key-32-chars-long-alpha-9182";
    private static final String NODE_V2_CIPHERTEXT =
            "v2:00112233445566778899aabb:7ddf60ffd6183c2fc4fb7eacc9364de6:2a3de0dd1255a9a971c481656494080087470dc649c234fa4af2385b0bd6bc836dc9c013a0714ebcb4bfe0019a25977d8cdeb0c4c3e612461d2a2ec1754b66";

    @Test
    void decryptsNodeGeneratedV2HkdfSha512Payload() throws Exception {
        PayloadDecryptor decryptor = new PayloadDecryptor(TEST_SECRET, null, null, null);
        JsonNode raw = MAPPER.readTree(
                "{\"encrypted\":\"" + NODE_V2_CIPHERTEXT + "\",\"environment\":\"production\"}");

        JsonNode result = decryptor.decryptIfEncrypted(raw, MAPPER);

        assertThat(result.get("title").asText()).isEqualTo("Coffee");
        assertThat(result.get("amount").asInt()).isEqualTo(250);
        assertThat(result.get("userEmail").asText()).isEqualTo("alice@example.com");
        assertThat(result.get("environment").asText()).isEqualTo("production");
        assertThat(result.has("encrypted")).isFalse();
    }

    @Test
    void fallsBackToPreviousKeyAndUatKey() throws Exception {
        PayloadDecryptor decryptor = new PayloadDecryptor(
                "newer-key-not-matching-32-chars-long-9999",
                TEST_SECRET,
                TEST_SECRET,
                null);
        JsonNode raw = MAPPER.readTree(
                "{\"encrypted\":\"" + NODE_V2_CIPHERTEXT + "\",\"environment\":\"uat\"}");

        JsonNode result = decryptor.decryptIfEncrypted(raw, MAPPER);

        assertThat(result.get("title").asText()).isEqualTo("Coffee");
        assertThat(result.get("environment").asText()).isEqualTo("uat");
    }

    @Test
    void leavesPlaintextOrUnmatchedPayloadsIntactWithoutThrowing() throws Exception {
        PayloadDecryptor noKeys = new PayloadDecryptor(null, null, null, null);
        JsonNode raw = MAPPER.readTree(
                "{\"encrypted\":\"" + NODE_V2_CIPHERTEXT + "\",\"environment\":\"production\"}");
        assertThat(noKeys.decryptIfEncrypted(raw, MAPPER)).isEqualTo(raw);

        JsonNode plain = MAPPER.readTree("{\"title\":\"Plain\",\"environment\":\"production\"}");
        assertThat(noKeys.decryptIfEncrypted(plain, MAPPER)).isEqualTo(plain);
    }
}
