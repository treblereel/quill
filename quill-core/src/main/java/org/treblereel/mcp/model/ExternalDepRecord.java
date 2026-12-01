package org.treblereel.mcp.model;

public record ExternalDepRecord(
        int classId,
        String externalType,
        String usageKind
) {
    /** A type outside the index that only a method body uses, not a signature. */
    public static final String CODE = "CODE";
}
