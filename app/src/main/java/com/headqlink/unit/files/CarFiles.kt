package com.headqlink.unit.files

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.net.URLDecoder

/**
 * Abre el explorador de archivos nativo del coche (DocumentsUI de Android) para instalar o
 * actualizar Qonecta Unit desde un pendrive USB sin pasar por Vivaldi, sin permisos de
 * instalación (`REQUEST_INSTALL_PACKAGES`) ni acceso a almacenamiento.
 *
 * En modo explorador (`FilesActivity`), tocar el `.apk` lanza el instalador de Android.
 * Si la unidad bloquea el explorador y cae en el selector (`ACTION_OPEN_DOCUMENT`), tocar el
 * icono `⤢` de la esquina del `.apk` abre igualmente el instalador del sistema.
 */
object CarFiles {

    const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    enum class OpenResult {
        BROWSER,
        PICKER,
        UNAVAILABLE,
    }

    /** Un almacenamiento visto por Android: su raíz en el explorador («primary» o el id del pen) y si es extraíble. */
    data class Volume(val rootId: String, val removable: Boolean)

    /** Puro: las raíces que se intentan abrir, el pen primero y la memoria interna después. */
    fun rootOrder(volumes: List<Volume>): List<String> =
        (volumes.filter { it.removable } + volumes.filterNot { it.removable }).map { it.rootId }.distinct()

    /** Puro: devuelve la primera raíz de pendrive USB extraíble montado, o null si no hay ninguno. */
    fun preferredUsbRoot(volumes: List<Volume>): String? =
        volumes.firstOrNull { it.removable }?.rootId

    /** Puro: convierte un tree URI o docId (`9F42-1B0E:Logs`) en una etiqueta corta y legible. */
    fun friendlyTreeLabel(rawOrDocId: String): String {
        val trimmed = rawOrDocId.trim()
        if (trimmed.isEmpty()) return "USB"
        val afterTree = trimmed.substringAfter("/tree/", trimmed).substringBefore("/document/")
        val decoded = runCatching {
            URLDecoder.decode(afterTree.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(afterTree).trim('/')
        val vol = decoded.substringBefore(':', "")
        val path = decoded.substringAfter(':', "").trim('/')
        val isPrimary = vol.equals("primary", ignoreCase = true) || vol.isEmpty()
        return when {
            isPrimary && path.isEmpty() -> "Almacenamiento interno"
            isPrimary -> path
            path.isEmpty() -> "USB $vol"
            else -> "USB $vol / $path"
        }
    }

    /**
     * Intent `ACTION_OPEN_DOCUMENT_TREE` para elegir una carpeta en el pendrive USB una sola vez
     * (y recordarla para exportaciones futuras en 1 toque sin llenar la memoria interna del coche).
     */
    fun openUsbTreeIntent(context: Context): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        if (Build.VERSION.SDK_INT >= 26) {
            val usbRoot = preferredUsbRoot(volumes(context))
            if (usbRoot != null) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildRootUri(EXTERNAL_STORAGE, usbRoot),
                )
            }
        }
    }

    /** Comprueba si Android sigue conservando permiso persistente de escritura sobre la carpeta elegida. */
    fun hasPersistedWriteAccess(context: Context, treeUri: Uri): Boolean = runCatching {
        context.contentResolver.persistedUriPermissions.any { it.uri == treeUri && it.isWritePermission }
    }.getOrDefault(false)

    /** Crea un documento nuevo dentro de la carpeta USB recordada, o devuelve null si el USB no está montado. */
    fun createFileInTree(
        context: Context,
        treeUri: Uri,
        fileName: String,
        mimeType: String = "text/plain",
    ): Uri? = runCatching {
        val resolver = context.contentResolver
        val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
    }.getOrNull()

    /**
     * Crea un `ACTION_CREATE_DOCUMENT` que abre el selector del sistema apuntando directamente
     * al pendrive USB (cuando hay uno conectado) para guardar logs sin ocupar la memoria interna del coche.
     */
    fun createDocumentIntent(
        context: Context,
        fileName: String,
        mimeType: String = "text/plain",
    ): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = mimeType
        putExtra(Intent.EXTRA_TITLE, fileName)
        if (Build.VERSION.SDK_INT >= 26) {
            val usbRoot = preferredUsbRoot(volumes(context))
            if (usbRoot != null) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildRootUri(EXTERNAL_STORAGE, usbRoot),
                )
            }
        }
    }

    fun volumes(context: Context): List<Volume> {
        if (Build.VERSION.SDK_INT < 24) return emptyList()
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return emptyList()
        return sm.storageVolumes.mapNotNull { v ->
            val mounted = v.state == Environment.MEDIA_MOUNTED || v.state == Environment.MEDIA_MOUNTED_READ_ONLY
            if (!mounted) return@mapNotNull null
            val id = if (v.isPrimary) "primary" else v.uuid ?: return@mapNotNull null
            Volume(id, v.isRemovable)
        }
    }

    /** Document IDs intentados al abrir la carpeta de actualizaciones del coche. */
    fun updatesFolderDocumentIds(): List<String> =
        listOf("primary:Download/QonectaUnit", "primary:Download")

    /** El explorador abierto en una raíz. */
    fun browse(rootId: String): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(DocumentsContract.buildRootUri(EXTERNAL_STORAGE, rootId), DocumentsContract.Root.MIME_TYPE_ITEM)

    /** El explorador abierto directamente en una subcarpeta concreta (`primary:Download/QonectaUnit`). */
    fun browseDirectory(docId: String): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE, docId), DocumentsContract.Document.MIME_TYPE_DIR)

    /** Comprueba si existe algún APK/archivo guardado en `Download/QonectaUnit`. */
    private fun hasQonectaUnitFolder(context: Context): Boolean {
        val legacyDir = runCatching {
            java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "QonectaUnit")
        }.getOrNull()
        if (legacyDir != null && legacyDir.isDirectory) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val found = runCatching {
                context.contentResolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(android.provider.MediaStore.Downloads._ID),
                    "${android.provider.MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("%QonectaUnit%"),
                    null,
                )?.use { it.count > 0 } ?: false
            }.getOrDefault(false)
            if (found) return true
        }
        return false
    }

    /**
     * Abre directamente la carpeta de actualizaciones (`Download/QonectaUnit` o `Download`)
     * y, si el explorador del coche no soporta abrir subcarpetas por URI, cae a [open].
     */
    fun openUpdatesFolder(
        context: Context,
        onLaunchPicker: ((Intent) -> Boolean)? = null,
    ): OpenResult {
        val needsNewTask = context !is Activity
        val docIds = if (hasQonectaUnitFolder(context)) {
            updatesFolderDocumentIds()
        } else {
            listOf("primary:Download")
        }
        for (docId in docIds) {
            val intent = browseDirectory(docId).apply {
                if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                return OpenResult.BROWSER
            }
        }
        return open(context, onLaunchPicker)
    }

    /** El selector de archivos de Android (el mismo que abre Vivaldi al subir un archivo). */
    fun picker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)

    /** Modos explorador completo (sin pasar por selector): pen primero, memoria interna, y app Archivos nativa. */
    fun browserIntents(context: Context): List<Intent> = buildList {
        val roots = rootOrder(volumes(context)).ifEmpty { listOf("primary") }
        for (root in roots) add(browse(root))
        if (Build.VERSION.SDK_INT >= 29) {
            add(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_FILES))
        }
        add(Intent(Intent.ACTION_MAIN).setClassName("com.android.documentsui", "com.android.documentsui.files.FilesActivity"))
        add(Intent(Intent.ACTION_MAIN).setClassName("com.google.android.documentsui", "com.android.documentsui.files.FilesActivity"))
    }

    /** Todas las formas de abrir archivos en orden: explorador primero y selector como último recurso. */
    fun intents(context: Context): List<Intent> = browserIntents(context) + picker()

    /**
     * Abre el explorador de archivos del coche. Si la unidad solo permite el selector
     * (`ACTION_OPEN_DOCUMENT`), usa [onLaunchPicker] si se aporta (para lanzar con `ActivityResultLauncher`)
     * o `startActivity(picker())`.
     */
    fun open(
        context: Context,
        onLaunchPicker: ((Intent) -> Boolean)? = null,
    ): OpenResult {
        val needsNewTask = context !is Activity
        for (intent in browserIntents(context)) {
            if (needsNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                return OpenResult.BROWSER
            }
        }
        val pickerIntent = picker()
        if (onLaunchPicker != null) {
            if (runCatching { onLaunchPicker(pickerIntent) }.getOrDefault(false)) {
                return OpenResult.PICKER
            }
        }
        if (needsNewTask) pickerIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (runCatching { context.startActivity(pickerIntent) }.isSuccess) {
            OpenResult.PICKER
        } else {
            OpenResult.UNAVAILABLE
        }
    }
}
