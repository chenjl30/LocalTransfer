package com.localtransfer.storage

/**
 * Pure-JVM helpers for resolving a transfer item's containing directory and mapping it
 * to Android ExternalStorageProvider `primary:<relative>` document IDs.
 */
object FolderPathHelper {

    const val DEFAULT_EXTERNAL_ROOT = "/storage/emulated/0"

    /**
     * Returns the directory path containing [fileOrDirPath], or [fileOrDirPath] itself
     * (without trailing slash) when [isKnownDirectory] is true.
     */
    fun resolveContainingDirPath(fileOrDirPath: String, isKnownDirectory: Boolean = false): String {
        val normalized = fileOrDirPath.trim().replace('\\', '/').trimEnd('/')
        if (normalized.isEmpty()) return DEFAULT_EXTERNAL_ROOT
        if (isKnownDirectory) return normalized
        val idx = normalized.lastIndexOf('/')
        return if (idx > 0) normalized.substring(0, idx) else normalized
    }

    /**
     * Converts an absolute path under [externalRoot] (e.g. `/storage/emulated/0/Download/LocalTransfer`)
     * into its relative path (`Download/LocalTransfer`), or `null` if outside external storage.
     */
    fun toExternalStorageRelativeDir(
        dirPath: String,
        externalRoot: String = DEFAULT_EXTERNAL_ROOT
    ): String? {
        val cleanRoot = externalRoot.trim().replace('\\', '/').trimEnd('/')
        val cleanDir = dirPath.trim().replace('\\', '/').trimEnd('/')
        if (cleanDir == cleanRoot) return ""
        val prefix = "$cleanRoot/"
        return if (cleanDir.startsWith(prefix)) {
            cleanDir.removePrefix(prefix).trim('/')
        } else {
            null
        }
    }

    /**
     * Extracts an absolute path from a `com.android.externalstorage.documents` document ID
     * such as `primary:DCIM/Camera/IMG_001.jpg`.
     */
    fun extractPrimaryPathFromDocumentId(
        docId: String,
        externalRoot: String = DEFAULT_EXTERNAL_ROOT
    ): String? {
        val clean = docId.trim()
        val colon = clean.indexOf(':')
        if (colon <= 0) return null
        val volume = clean.substring(0, colon)
        if (!volume.equals("primary", ignoreCase = true)) return null
        val rel = clean.substring(colon + 1).replace('\\', '/').trim('/')
        val cleanRoot = externalRoot.trim().replace('\\', '/').trimEnd('/')
        return if (rel.isEmpty()) cleanRoot else "$cleanRoot/$rel"
    }
}
