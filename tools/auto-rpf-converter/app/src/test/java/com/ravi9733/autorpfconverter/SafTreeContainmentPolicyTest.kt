package com.ravi9733.autorpconverter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafTreeContainmentPolicyTest {
    @Test
    fun detectsTheExactOutputDirectoryInsideTheSourceTree() {
        assertTrue(
            SafTreeContainmentPolicy.isSameDirectory(
                "com.android.externalstorage.documents",
                "primary:Download/GTA-V/converted",
                "com.android.externalstorage.documents",
                "primary:Download/GTA-V/converted"
            )
        )
    }

    @Test
    fun differentDirectoriesFromTheSameProviderAreNotTheSameDocument() {
        assertFalse(
            SafTreeContainmentPolicy.isSameDirectory(
                "com.android.externalstorage.documents",
                "primary:Download/GTA-V",
                "com.android.externalstorage.documents",
                "primary:Download/Converted"
            )
        )
    }

    @Test
    fun documentIdsFromDifferentProvidersAreNeverComparedAsTheSameFolder() {
        assertFalse(
            SafTreeContainmentPolicy.isSameDirectory(
                "com.android.externalstorage.documents",
                "primary:Download/GTA-V",
                "com.google.android.apps.docs.storage",
                "root/document/123"
            )
        )
    }

    @Test
    fun missingProviderIdentityFailsTheEqualityCheck() {
        assertFalse(SafTreeContainmentPolicy.isSameDirectory(null, "id", "provider", "id"))
        assertFalse(SafTreeContainmentPolicy.isSameDirectory("provider", null, "provider", "id"))
        assertFalse(SafTreeContainmentPolicy.isSameDirectory("provider", "id", "provider", null))
    }
}
