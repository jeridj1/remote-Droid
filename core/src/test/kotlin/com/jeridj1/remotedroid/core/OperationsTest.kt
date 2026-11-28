package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationsTest {

    @Test
    fun everyAllowlistedOperationHasAnArgumentContract() {
        for (operation in AllowedOperations.all) {
            assertTrue("missing argument contract for $operation", OperationArguments.isImplemented(operation))
        }
    }

    @Test
    fun operationsWithoutArgumentsRejectSurpriseArguments() {
        assertNull(OperationArguments.validate(AllowedOperations.DEVICE_STATUS, emptyMap()))
        assertEquals(
            "Unexpected argument 'shell'",
            OperationArguments.validate(AllowedOperations.DEVICE_STATUS, mapOf("shell" to "id"))
        )
    }

    @Test
    fun forceStopNeedsAValidPackageName() {
        assertEquals(
            "Missing argument 'package'",
            OperationArguments.validate(AllowedOperations.APPS_STOP, emptyMap())
        )
        assertEquals(
            "Invalid package name",
            OperationArguments.validate(AllowedOperations.APPS_STOP, mapOf("package" to "-rf"))
        )
        assertEquals(
            "Invalid package name",
            OperationArguments.validate(AllowedOperations.APPS_STOP, mapOf("package" to "nodots"))
        )
        assertNull(
            OperationArguments.validate(
                AllowedOperations.APPS_STOP,
                mapOf("package" to "com.mojang.minecraftpe")
            )
        )
    }

    @Test
    fun filePathsMustStayInsideSharedStorageOrTheRootDirectory() {
        assertNull(
            OperationArguments.validate(AllowedOperations.FILES_LIST, mapOf("path" to "/sdcard/Download"))
        )
        assertNull(
            OperationArguments.validate(
                AllowedOperations.FILES_PULL,
                mapOf("path" to "/data/adb/remotedroid/session.log")
            )
        )
        assertEquals(
            "Path is outside the shared storage roots",
            OperationArguments.validate(AllowedOperations.FILES_LIST, mapOf("path" to "/data/data/com.android.settings"))
        )
        assertEquals(
            "Path must be absolute",
            OperationArguments.validate(AllowedOperations.FILES_LIST, mapOf("path" to "sdcard"))
        )
        assertEquals(
            "Path traversal is not allowed",
            OperationArguments.validate(AllowedOperations.FILES_LIST, mapOf("path" to "/sdcard/../data/adb"))
        )
    }

    @Test
    fun unknownOperationHasNoContract() {
        assertNotNull(OperationArguments.validate("shell.exec", emptyMap()))
    }
}
