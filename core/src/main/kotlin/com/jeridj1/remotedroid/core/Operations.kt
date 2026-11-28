package com.jeridj1.remotedroid.core

/**
 * Argument contract for every allowlisted operation.
 *
 * The envelope validates that an operation is known at all; this validates the arguments of
 * that operation. Both are needed: an envelope with no `package` for `apps.stop` is signed
 * correctly and still has to be refused before anything privileged runs.
 *
 * Unknown argument names are refused rather than ignored, so a command cannot smuggle a
 * parameter that a later version of the runner might start honouring.
 */
object OperationArguments {

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*){1,15}$")
    private const val MAX_PATH = 512

    /**
     * Files are limited to shared storage and the root-side directory. Remote Droid never
     * reads another app's private data, so a stolen controller cannot exfiltrate it.
     */
    private val ALLOWED_PATH_ROOTS = listOf(
        "/sdcard/",
        "/storage/emulated/0/",
        "/storage/self/primary/",
        "/data/adb/remotedroid/"
    )

    /** operation -> (argument name -> required) */
    private val SPECS: Map<String, Map<String, Boolean>> = mapOf(
        AllowedOperations.DEVICE_STATUS to emptyMap(),
        AllowedOperations.NETWORK_STATUS to emptyMap(),
        AllowedOperations.NETWORK_CONNECT to emptyMap(),
        AllowedOperations.NETWORK_DISCONNECT to emptyMap(),
        AllowedOperations.APPS_LIST to emptyMap(),
        AllowedOperations.APPS_STOP to mapOf("package" to true),
        AllowedOperations.FILES_LIST to mapOf("path" to true),
        AllowedOperations.FILES_PULL to mapOf("path" to true),
        AllowedOperations.FILES_PUSH to emptyMap(),
        AllowedOperations.ADB_ENABLE to emptyMap(),
        AllowedOperations.ADB_DISABLE to emptyMap(),
        AllowedOperations.SCREEN_START to emptyMap(),
        AllowedOperations.SCREEN_FRAME to emptyMap(),
        AllowedOperations.SCREEN_STOP to emptyMap(),
        AllowedOperations.CAMERA_START to emptyMap(),
        AllowedOperations.CAMERA_FRAME to emptyMap(),
        AllowedOperations.CAMERA_STOP to emptyMap(),
        AllowedOperations.HARDWARE_USB_LIST to emptyMap(),
        AllowedOperations.SESSION_CLOSE to emptyMap()
    )

    /** Operations the device runner knows how to execute. */
    fun isImplemented(operation: String): Boolean = SPECS.containsKey(operation)

    fun requiredArguments(operation: String): Set<String> =
        SPECS[operation].orEmpty().filterValues { it }.keys

    /** Returns null when the arguments are acceptable, otherwise a reason. */
    fun validate(operation: String, arguments: Map<String, String>): String? {
        val spec = SPECS[operation] ?: return "Operation is not implemented"
        for (name in arguments.keys) {
            if (name !in spec) return "Unexpected argument '$name'"
        }
        for ((name, required) in spec) {
            if (required && arguments[name].isNullOrEmpty()) return "Missing argument '$name'"
        }
        return when (operation) {
            AllowedOperations.APPS_STOP -> {
                val pkg = arguments.getValue("package")
                if (!PACKAGE_NAME.matches(pkg)) "Invalid package name" else null
            }
            AllowedOperations.FILES_LIST, AllowedOperations.FILES_PULL ->
                validatePath(arguments.getValue("path"))
            else -> null
        }
    }

    private fun validatePath(path: String): String? {
        if (!path.startsWith("/")) return "Path must be absolute"
        if (path.length > MAX_PATH) return "Path is too long"
        if (path.split('/').any { it == ".." }) return "Path traversal is not allowed"
        if (path.any { it.code < 0x20 }) return "Path contains a control character"
        if (ALLOWED_PATH_ROOTS.none { path.startsWith(it) }) {
            return "Path is outside the shared storage roots"
        }
        return null
    }
}
