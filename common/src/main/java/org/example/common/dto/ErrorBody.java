package org.example.common.dto;

/** Error body for every non-2xx REST response. error = machine code, message = human text. */
public record ErrorBody(String error, String message) {}
