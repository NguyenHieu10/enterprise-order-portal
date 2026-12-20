package com.enterprise.portal.dto.response;

/**
 * Structured representation of one row returned by MySQL {@code EXPLAIN}.
 */
public record ExplainPlanRow(
        String table,
        String accessType,
        String possibleKeys,
        String keyUsed,
        Integer keyLen,
        Long estimatedRows,
        Double filtered,
        String extra) {

    public boolean isFullTableScan() {
        return "ALL".equalsIgnoreCase(accessType);
    }

    public boolean usesCoveringIndex() {
        return hasExtraToken("Using index");
    }

    public boolean usesFilesort() {
        return hasExtraToken("Using filesort");
    }

    private boolean hasExtraToken(String expectedToken) {
        if (extra == null || extra.isBlank()) {
            return false;
        }
        // Tách riêng từng token theo ';' để khớp chính xác "Using index", không bắt nhầm "Using index condition"
        for (String token : extra.split(";")) {
            if (expectedToken.equalsIgnoreCase(token.strip())) {
                return true;
            }
        }
        return false;
    }
}
