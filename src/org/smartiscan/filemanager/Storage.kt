package org.smartiscan.filemanager

import android.app.job.*
import android.content.*
import android.database.*
import android.database.sqlite.*
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.*
import android.webkit.MimeTypeMap
import java.io.*
import java.util.UUID
import java.util.concurrent.Executors

internal object Archive {
    // PackageManager can omit the ABI for a system APK with embedded libraries.
    @Volatile private var loaded = false

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        try {
            System.loadLibrary("smartiscan_archive")
        } catch (e: UnsatisfiedLinkError) {
            val abi = Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: throw e
            System.load(
                context.applicationInfo.sourceDir + "!/lib/" + abi + "/libsmartiscan_archive.so"
            )
        }
        loaded = true
    }

    external fun unpack(source: String, destination: String): Boolean
}

internal val documents =
    setOf(
        "pdf",
        "doc",
        "docx",
        "xls",
        "xlsx",
        "ppt",
        "pptx",
        "txt",
        "md",
        "rtf",
        "csv",
        "pages",
        "key",
        "numbers",
        "odt",
        "ods",
        "odp",
        "epub",
        "html",
    )
internal val archives = setOf("zip", "rar", "7z", "gz", "tgz", "tar")
internal val code =
    setOf(
        "java",
        "kt",
        "rs",
        "py",
        "sh",
        "css",
        "js",
        "json",
        "cpp",
        "c",
        "h",
        "xml",
        "log",
        "ini",
        "conf",
        "yaml",
        "md",
        "csv",
    )
internal val File.ext
    get() = extension.lowercase()
internal val File.mime
    get() =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "apk" -> "application/vnd.android.package-archive"
                "md" -> "text/markdown"
                "7z" -> "application/x-7z-compressed"
                "rar" -> "application/vnd.rar"
                else -> if (ext in code) "text/plain" else "application/octet-stream"
            }

internal fun File.kind() =
    when {
        ext in archives -> 7
        ext == "apk" -> 6
        ext in documents -> 5
        mime.startsWith("image/") -> 2
        mime.startsWith("audio/") -> 3
        mime.startsWith("video/") -> 4
        else -> -1
    }

internal fun File.under(root: File) = this == root || path.startsWith(root.path + "/")

internal fun leaf(s: String): String {
    require(
        s.isNotBlank() &&
            s != "." &&
            s != ".." &&
            s.toByteArray().size <= 255 &&
            s.none { it == '/' || it == '\\' || it.isISOControl() }
    )
    return s
}

internal fun File.child(s: String) = File(this, leaf(s)).also { require(it.canonicalFile == it) }

internal fun InputStream.pump(out: OutputStream, limit: Long, progress: (Int) -> Unit = {}): Long {
    val data = ByteArray(128 * 1024)
    var n = 0L
    while (true) {
        val size = read(data)
        if (size < 0) return n
        check(size > 0 && size <= limit - n)
        progress(size)
        out.write(data, 0, size)
        n += size
    }
}

internal fun children(dir: File, limit: Int = 20000): List<File> =
    java.nio.file.Files.newDirectoryStream(dir.toPath()).use { stream ->
        stream
            .asSequence()
            .take(limit + 1)
            .map { it.toFile() }
            .toList()
            .also { check(it.size <= limit) }
    }

internal class Store private constructor(private val app: Context) :
    SQLiteOpenHelper(app, "files.db", null, 1) {
    companion object {
        @Volatile private var instance: Store? = null

        fun get(c: Context) =
            instance
                ?: synchronized(this) {
                    instance ?: Store(c.applicationContext).also { instance = it }
                }

        const val DAY = 86400000L
    }

    val changes = Uri.parse("content://org.smartiscan.filemanager.files/changes")

    private fun privateDir(parent: File, name: String) =
        parent.canonicalFile.child(name).apply { check(isDirectory || mkdirs() || isDirectory) }

    val trash
        get() = privateDir(app.filesDir, "trash")

    val temp
        get() = privateDir(app.cacheDir, "view")

    fun workspace(): File {
        val dir = temp
        val existing = children(dir, 64)
        val expiry = System.currentTimeMillis() - DAY
        existing.filter { it.lastModified() < expiry }.forEach { it.deleteRecursively() }
        check(existing.count { it.exists() } < 64 && dir.usableSpace > 320L.shl(20))
        return dir.child(UUID.randomUUID().toString())
    }

    fun roots() =
        app.getSystemService(StorageManager::class.java)
            .storageVolumes
            .mapNotNull { it.directory?.canonicalFile?.takeIf { f -> f.isDirectory } }
            .distinct()

    fun accessible(file: File, volumes: List<File>) =
        volumes.any {
            file.under(it) &&
                !file.under(File(it, "Android/data")) &&
                !file.under(File(it, "Android/obb"))
        }

    fun shared(f: File): File {
        val volumes = roots()
        require(f.isAbsolute && f == f.canonicalFile && f !in volumes && accessible(f, volumes))
        return f
    }

    fun readable(f: File): File {
        if (f.under(temp) && f != temp && f == f.canonicalFile) return f
        return shared(f)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE bin(id TEXT PRIMARY KEY,source TEXT,deleted INTEGER)")
        db.execSQL("CREATE TABLE marks(path TEXT PRIMARY KEY,color INTEGER)")
        db.execSQL("CREATE TABLE recent(path TEXT PRIMARY KEY,stamp INTEGER)")
        db.execSQL("CREATE TABLE grants(id TEXT PRIMARY KEY,path TEXT,expires INTEGER)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    fun notifyUi() = app.contentResolver.notifyChange(changes, null)

    fun mark(files: List<File>, color: Int) {
        files.forEach { f ->
            val path = shared(f).path
            if (color < 0) writableDatabase.delete("marks", "path=?", arrayOf(path))
            else
                writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO marks VALUES (?,?)",
                    arrayOf(path, color),
                )
        }
    }

    fun colors() =
        buildMap<String, Int> {
            readableDatabase.rawQuery("SELECT path,color FROM marks LIMIT 20000", null).use { c ->
                while (c.moveToNext()) put(c.getString(0), c.getInt(1))
            }
        }

    fun recent() = buildList {
        readableDatabase
            .rawQuery("SELECT path FROM recent ORDER BY stamp DESC LIMIT 500", null)
            .use { c ->
                while (c.moveToNext()) File(c.getString(0))
                    .takeIf { it.isFile && it == it.canonicalFile }
                    ?.let { add(it) }
            }
    }

    fun record(f: File) {
        if (f.under(temp)) return
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO recent VALUES (?,?)",
            arrayOf(shared(f).path, System.currentTimeMillis()),
        )
        prune()
    }

    private fun prune() =
        writableDatabase.execSQL(
            "DELETE FROM recent WHERE path IN (SELECT path FROM recent ORDER BY stamp DESC LIMIT -1 OFFSET 500)"
        )

    fun relocate(old: File, new: File?) {
        val db = writableDatabase
        for (table in listOf("recent", "marks")) {
            if (new == null)
                db.delete(table, "path=? OR instr(path,?)=1", arrayOf(old.path, old.path + "/"))
            else
                db.execSQL(
                    "UPDATE OR REPLACE " +
                        table +
                        " SET path=?||substr(path,length(?)+1) WHERE path=? OR instr(path,?)=1",
                    arrayOf(new.path, old.path, old.path, old.path + "/"),
                )
        }
        db.delete("grants", "path=? OR instr(path,?)=1", arrayOf(old.path, old.path + "/"))
    }

    // Bounded breadth-first traversal. Never follow aliases, links or app-private trees.
    fun scan(start: File? = null): List<File> {
        val result = ArrayList<File>()
        val queue = ArrayDeque<Pair<File, Int>>()
        val volumes = roots()
        if (start != null) {
            require(
                start.canonicalFile == start && (start.under(temp) || accessible(start, volumes))
            )
            queue.add(start to 0)
        } else volumes.forEach { queue.add(it to 0) }
        while (queue.isNotEmpty() && result.size < 50000) {
            if (Thread.interrupted()) throw InterruptedException()
            val (base, depth) = queue.removeFirst()
            if (depth >= 32 || base.canonicalFile != base) continue
            try {
                java.nio.file.Files.newDirectoryStream(base.toPath()).use { stream ->
                    for (path in stream) {
                        val file = path.toFile()
                        if (
                            file.name.startsWith('.') ||
                                java.nio.file.Files.isSymbolicLink(path) ||
                                volumes.any {
                                    file == File(it, "Android/data") ||
                                        file == File(it, "Android/obb")
                                }
                        )
                            continue
                        if (file.isDirectory && file.canRead()) queue.add(file to depth + 1)
                        result.add(file)
                        if (result.size == 50000) break
                    }
                }
            } catch (_: IOException) {
                continue
            } catch (_: java.nio.file.DirectoryIteratorException) {
                continue
            }
        }
        return result
    }

    fun updateRecent(all: List<File>) {
        val db = writableDatabase
        val prefs = app.getSharedPreferences("index", 0)
        val since = prefs.getLong("checkpoint", 0L)
        val now = System.currentTimeMillis()
        val latest =
            all.asSequence()
                .filter { it.isFile }
                .map { it to it.lastModified() }
                .filter { it.second in (since + 1)..now }
                .sortedByDescending { it.second }
                .take(500)
                .toList()
        db.beginTransaction()
        try {
            for ((f, time) in latest) db.execSQL(
                "INSERT OR IGNORE INTO recent VALUES (?,?)",
                arrayOf(f.path, time),
            )
            prune()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        prefs.edit().putLong("checkpoint", now).apply()
    }

    fun trashEntries() =
        buildMap<File, File> {
            readableDatabase
                .rawQuery("SELECT id,source FROM bin ORDER BY deleted DESC", null)
                .use { c ->
                    while (c.moveToNext()) {
                        val f = trash.child(c.getString(0))
                        if (f.exists()) put(f, File(c.getString(1)))
                    }
                }
        }

    fun discard(f: File) {
        require(f.parentFile == trash && f.canonicalFile == f)
        check(f.deleteRecursively())
        writableDatabase.delete("bin", "id=?", arrayOf(f.name))
    }

    fun cleanup() {
        val now = System.currentTimeMillis()
        readableDatabase
            .rawQuery("SELECT id FROM bin WHERE deleted<?", arrayOf((now - 30 * DAY).toString()))
            .use { c -> while (c.moveToNext()) discard(trash.child(c.getString(0))) }
        writableDatabase.delete("grants", "expires<?", arrayOf(now.toString()))
        children(temp, 64)
            .filter { it.lastModified() < now - DAY }
            .forEach { it.deleteRecursively() }
    }

    fun grant(file: File): Uri {
        require(readable(file).isFile)
        val id = UUID.randomUUID().toString()
        writableDatabase.execSQL(
            "INSERT INTO grants VALUES (?,?,?)",
            arrayOf(id, file.path, System.currentTimeMillis() + 3600000),
        )
        return changes.buildUpon().path("read").appendPath(id).appendPath(file.name).build()
    }

    fun resolve(uri: Uri): File {
        require(uri.pathSegments.size == 3 && uri.pathSegments.first() == "read")
        readableDatabase
            .rawQuery(
                "SELECT path FROM grants WHERE id=? AND expires>?",
                arrayOf(uri.pathSegments[1], System.currentTimeMillis().toString()),
            )
            .use {
                if (!it.moveToFirst()) throw FileNotFoundException()
                return readable(File(it.getString(0))).also { f ->
                    if (f.name != uri.lastPathSegment || !f.isFile) throw FileNotFoundException()
                }
            }
    }
}

class ShareProvider : ContentProvider() {
    private val store
        get() = Store.get(requireNotNull(context))

    override fun onCreate() = true

    override fun getType(uri: Uri) = runCatching { store.resolve(uri).mime }.getOrNull()

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val f = store.resolve(uri)
        val fields =
            mapOf(OpenableColumns.DISPLAY_NAME to f.name, OpenableColumns.SIZE to f.length())
        val keys = fields.keys.filter { projection == null || it in projection }
        return MatrixCursor(keys.toTypedArray()).apply { addRow(keys.map { fields[it] }) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        return ParcelFileDescriptor.open(store.resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

class Maintenance : JobService() {
    private val worker = Executors.newSingleThreadExecutor()
    private var running: java.util.concurrent.Future<*>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running =
            worker.submit {
                val result = runCatching {
                    val s = Store.get(this)
                    s.cleanup()
                    if (Environment.isExternalStorageManager()) s.updateRecent(s.scan())
                }
                if (!Thread.currentThread().isInterrupted) jobFinished(params, result.isFailure)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel(true)
        return true
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
