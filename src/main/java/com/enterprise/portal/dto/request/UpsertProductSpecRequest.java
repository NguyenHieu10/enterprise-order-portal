package com.enterprise.portal.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * Payload for creating or replacing dynamic technical specifications of a product in MongoDB.
 */
public record UpsertProductSpecRequest(
        @NotNull(message = "attributes must not be null")
        @Size(max = 50, message = "attributes must contain at most 50 entries")
        Map<String, Object> attributes,
        @Size(max = 30, message = "tags must contain at most 30 entries")
        List<String> tags) {
}
