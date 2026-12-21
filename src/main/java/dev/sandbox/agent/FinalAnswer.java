package dev.sandbox.agent;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/**
 * The agent's final answer. The JSON schema the model must follow is derived from this
 * record, and the model's reply is parsed back into it: no free-text parsing.
 */
public record FinalAnswer(
        @JsonPropertyDescription("The answer for the user. Plain text.")
        String answer,

        @JsonPropertyDescription(
                "One short sentence: how you got the answer, e.g. which computation you ran or why no code was needed.")
        String reason) {}
