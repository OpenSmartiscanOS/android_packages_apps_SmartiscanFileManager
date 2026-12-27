package org.smartiscan.filemanager

import android.app.*
import android.content.*
import android.media.MediaScannerConnection
import android.os.*
import java.io.*
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.*

internal enum class Task {
    COPY,
    MOVE,
    BIN,
    RESTORE,
    ERASE,
    CLEAR,
    ZIP,
    EXTRACT,
}

class TransferService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val canceled = AtomicBoolean()
    private var busy = false
    private val store by lazy { Store.get(this) }
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private var done = 0L
    private var last = 0L
    private var entries = 0
    private var label = ""

    override fun onBind(intent: Intent) = null

    private fun status(): Notification {
        val stop =
            PendingIntent.getService(
                this,
                1,
                Intent(this, TransferService::class.java).setAction("cancel"),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(this, "transfer")
            .setContentTitle(label)
            .setContentText("已处理 " + android.text.format.Formatter.formatShortFileSize(this, done))
            .setSmallIcon(R.drawable.folder)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "取消", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent, flags: Int, id: Int): Int {
        if (intent.action == "cancel") {
            canceled.set(true)
            if (!busy) stopSelf()
            return START_NOT_STICKY
        }
        if (busy) {
            getSharedPreferences("transfer", 0).edit().putString("message", "请等待当前操作完成").apply()
            store.notifyUi()
            return START_NOT_STICKY
        }
        busy = true
        canceled.set(false)
        done = 0
        entries = 0
        val task = Task.valueOf(requireNotNull(intent.action))
        val files = intent.getStringArrayListExtra("files").orEmpty().map { File(it) }
        val target = intent.getStringExtra("target")?.let { File(it) }
        label =
            when (task) {
                Task.COPY -> "正在复制"
                Task.MOVE -> "正在移动"
                Task.BIN -> "正在移至回收站"
                Task.RESTORE -> "正在恢复"
                Task.CLEAR,
                Task.ERASE -> "正在删除"
                Task.ZIP -> "正在压缩"
                Task.EXTRACT -> "正在解压"
            }
        nm.createNotificationChannel(
            NotificationChannel("transfer", "文件操作", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(45, status())
        worker.execute {
            val result = runCatching { runTask(task, files, target) }
            val msg =
                when {
                    result.isSuccess -> "操作完成"
                    canceled.get() -> "已取消"
                    result.exceptionOrNull() is FileAlreadyExistsException -> "同名文件已存在"
                    else -> "操作失败，请检查可用空间和文件权限"
                }
            getSharedPreferences("transfer", 0).edit().putString("message", msg).apply()
            store.notifyUi()
            main.post {
                busy = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        canceled.set(true)
        stopSelf()
    }

    override fun onDestroy() {
        canceled.set(true)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun tick(bytes: Int = 0) {
        if (canceled.get()) throw InterruptedIOException()
        done += bytes
        val now = SystemClock.uptimeMillis()
        if (now - last > 350) {
            last = now
            nm.notify(45, status())
        }
    }

    private fun visit(f: File, depth: Int) {
        tick()
        check(
            ++entries <= 50000 && depth <= 40 && f == f.canonicalFile && (f.isFile || f.isDirectory)
        )
    }

    private fun copy(from: File, to: File, depth: Int) {
        visit(from, depth)
        if (from.isDirectory) {
            check(to.mkdir())
            for (f in children(from, 50000 - entries)) copy(f, to.child(f.name), depth + 1)
        } else {
            check(to.createNewFile())
            val len = from.length()
            from.inputStream().use { input ->
                to.outputStream().use { output ->
                    check(input.pump(output, len, ::tick) == len)
                    output.fd.sync()
                }
            }
        }
    }

    private fun zip(file: File, name: String, out: ZipOutputStream, depth: Int) {
        visit(file, depth)
        out.putNextEntry(ZipEntry(if (file.isDirectory) name + "/" else name))
        if (file.isFile) {
            val size = file.length()
            file.inputStream().use { check(it.pump(out, size, ::tick) == size) }
        }
        out.closeEntry()
        if (file.isDirectory)
            for (child in children(file, 50000 - entries)) zip(
                child,
                name + "/" + leaf(child.name),
                out,
                depth + 1,
            )
    }

    private fun publish(dest: File, make: (File) -> Unit) {
        val parent = requireNotNull(dest.parentFile)
        check(parent.isDirectory && parent == parent.canonicalFile)
        if (dest.exists()) throw FileAlreadyExistsException(dest)
        val tmp = parent.child(".fm-" + UUID.randomUUID())
        try {
            make(tmp)
            tick()
            check(parent == parent.canonicalFile && !dest.exists())
            java.nio.file.Files.move(tmp.toPath(), dest.toPath())
        } finally {
            if (tmp.exists() && tmp.canonicalFile == tmp) tmp.deleteRecursively()
        }
    }

    private fun move(src: File, dest: File, remove: Boolean) {
        check(!dest.under(src) && src.exists() && src.canonicalFile == src)
        if (dest.exists()) throw FileAlreadyExistsException(dest)
        if (
            remove &&
                src.toPath().fileSystem == dest.toPath().fileSystem &&
                android.system.Os.stat(src.path).st_dev ==
                    android.system.Os.stat(requireNotNull(dest.parentFile).path).st_dev
        ) {
            java.nio.file.Files.move(src.toPath(), dest.toPath())
            return
        }
        publish(dest) { copy(src, it, 0) }
        if (remove) check(src.deleteRecursively())
    }

    private fun runTask(task: Task, files: List<File>, target: File?) {
        if (task == Task.CLEAR) {
            for (item in store.trashEntries().keys) {
                tick()
                store.discard(item)
            }
            return
        }
        check(files.size in 1..4096)
        if (task == Task.ZIP) {
            val dst = store.shared(requireNotNull(target))
            files.forEach { check(!dst.under(store.shared(it))) }
            publish(dst) { tmp ->
                ZipOutputStream(
                        java.nio.file.Files.newOutputStream(
                            tmp.toPath(),
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                        )
                    )
                    .use { out -> files.forEach { zip(it, leaf(it.name), out, 0) } }
            }
            scan(dst)
            return
        }
        val bin =
            if (task == Task.RESTORE || task == Task.ERASE) store.trashEntries() else emptyMap()
        for (f in files) {
            tick()
            when (task) {
                Task.BIN -> {
                    store.shared(f)
                    val id = UUID.randomUUID().toString()
                    val dst = store.trash.child(id)
                    store.writableDatabase.execSQL(
                        "INSERT INTO bin VALUES (?,?,?)",
                        arrayOf(id, f.path, System.currentTimeMillis()),
                    )
                    try {
                        move(f, dst, true)
                    } catch (e: Exception) {
                        if (!dst.exists()) store.writableDatabase.delete("bin", "id=?", arrayOf(id))
                        throw e
                    }
                    store.relocate(f, null)
                    scan(f)
                }
                Task.RESTORE -> {
                    val dst = store.shared(bin.getValue(f))
                    val parent = requireNotNull(dst.parentFile)
                    check(parent.isDirectory || parent.mkdirs())
                    move(f, dst, true)
                    store.discard(f)
                    scan(dst)
                }
                Task.ERASE -> {
                    check(f in bin)
                    store.discard(f)
                }
                Task.MOVE,
                Task.COPY,
                Task.EXTRACT -> {
                    val dst = store.shared(requireNotNull(target).child(f.name))
                    if (task == Task.EXTRACT) store.readable(f) else store.shared(f)
                    move(f, dst, task == Task.MOVE)
                    if (task == Task.MOVE) {
                        store.relocate(f, dst)
                        scan(f)
                    }
                    scan(dst)
                }
                else -> error("task")
            }
        }
    }

    private fun scan(f: File) = MediaScannerConnection.scanFile(this, arrayOf(f.path), null, null)
}
