package com.ravi9733.autorpconverter

/**
 * Compares opaque Android SAF document identities. Document IDs are provider-defined,
 * so they are compared exactly and only within the same provider authority.
 */
internal object SafTreeContainmentPolicy {
    fun isSameDirectory(
        candidateAuthority: String?,
        candidateDocumentId: String?,
        destinationAuthority: String?,
        destinationDocumentId: String?
    ): Boolean {
        if (candidateAuthority.isNullOrBlank() || destinationAuthority.isNullOrBlank()) return false
        if (candidateDocumentId.isNullOrBlank() || destinationDocumentId.isNullOrBlank()) return false
        return candidateAuthority == destinationAuthority &&
            candidateDocumentId == destinationDocumentId
    }
}
