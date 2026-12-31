package org.smartiscan.filemanager

import android.app.Activity
import android.app.ActivityOptions
import android.app.job.*
import android.content.*
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.*
import android.net.Uri
import android.os.*
import android.provider.*
import android.text.*
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.*
import android.window.OnBackInvokedDispatcher
import java.io.*
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.ui.*
import org.smartiscan.ui.app.AlertDialog
import org.smartiscan.ui.widget.*

private val categories = listOf("最近使用", "下载", "图片", "音乐", "视频", "文稿", "安装文件", "压缩包")
private val types =
    listOf("recent", "download", "image", "music", "video", "document", "install", "compress")
private val sorts = listOf("名称", "修改时间", "大小", "类型")
private val operations = listOf("分享", "移动", "复制", "删除", "更多")
private val buttons = listOf("share", "move", "copy", "delete", "more")
private val markNames = listOf("灰色", "绿色", "橙色", "红色", "蓝色", "紫色", "粉色", "青色")
private val palette =
    listOf(
        0xffa4a4a4,
        0xff76be45,
        0xffff9f2b,
        0xfff15244,
        0xff4399fb,
        0xff986bdc,
        0xffdf68a7,
        0xff41b7c7,
    )
private const val HOME = -1
private const val FOLDER = -2
private const val BIN = -3
private const val SEARCH = -4
private const val SETTINGS = -5
private const val APPS = -6

private data class Page(
    val kind: Int = HOME,
    val dir: File? = null,
    val archive: File? = null,
    val title: String = "文件管理",
    val query: String = "",
)

private data class Row(
    val f: File,
    val folder: Boolean,
    val name: String,
    val size: String,
    val length: Long,
    val date: Long,
    val icon: String,
    val tag: Int?,
)

private data class Volume(val file: File, val caption: String, val free: String)

private data class Home(val volumes: List<Volume>, val counts: List<Int>)

class MainActivity : Activity() {
    private val store by lazy { Store.get(this) }
    private val theme by lazy { ThemeManager.from(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private val thumbnails = Executors.newFixedThreadPool(2)
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable {
        if (preview == null && page.kind != SEARCH && !editing && !opening) render()
    }
    private val history = ArrayDeque<Page>()
    private var page = Page()
    private lateinit var root: LinearLayout
    private var epoch = 0
    @Volatile private var order = 3
    @Volatile private var reverse = false
    private var grid = false
    private var editing = false
    private val selected = linkedSetOf<File>()
    private var rows = listOf<Row>()
    private var pending: Pair<Task, List<File>>? = null
    private var preview: Preview? = null
    private var opening = false
    private var expanded = false
    private var picking = false
    private var allowed = false
    private var searchToken = 0
    private var cache = Home(emptyList(), List(8) { 0 })
    private val change =
        object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (uri == store.changes) {
                    val prefs = getSharedPreferences("transfer", 0)
                    prefs.getString("message", null)?.let {
                        tip(it)
                        prefs.edit().remove("message").apply()
                    }
                }
                handler.removeCallbacks(refresh)
                handler.postDelayed(refresh, 350)
            }
        }
    private val watchers = mutableListOf<FileObserver>()
    private val themeChanged =
        ThemeManager.ThemeListener {
            if (!isDestroyed && !opening && root.childCount > 0) {
                preview?.retile() ?: render()
            }
        }

    private fun <T> load(job: () -> T, show: (T) -> Unit) {
        val generation = epoch
        worker.execute {
            val result = runCatching(job)
            handler.post {
                if (isDestroyed || isFinishing || generation != epoch) return@post
                result.onSuccess(show).onFailure {
                    opening = false
                    val at =
                        it.stackTrace.firstOrNull { frame ->
                            frame.className.startsWith(packageName)
                        }
                    android.util.Log.w(
                        "FileManager",
                        "Read failed: " +
                            it.javaClass.simpleName +
                            " at " +
                            at?.fileName +
                            ":" +
                            at?.lineNumber,
                    )
                    tip(if (it is SecurityException) "没有访问权限" else "无法读取，文件无效或超出安全限制")
                    if (intent.action == Intent.ACTION_VIEW && root.childCount == 0) finish()
                }
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = FrameLayout(this)
        body.setBackgroundColor(Color.WHITE)
        body.setOnApplyWindowInsetsListener { v, i ->
            val pad =
                i.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.ime() or
                        WindowInsets.Type.displayCutout()
                )
            v.setPadding(pad.left, pad.top, pad.right, if (pad.bottom > p(75)) pad.bottom else 0)
            i
        }
        root = column()
        body.addView(root, FrameLayout.LayoutParams(FILL, FILL))
        setContentView(body)
        window.insetsController?.apply {
            hide(WindowInsets.Type.navigationBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT
        ) {
            back()
        }
        theme.addListener(mainExecutor, themeChanged)
        picking = intent.action in listOf(Intent.ACTION_GET_CONTENT, Intent.ACTION_PICK)
        page =
            when (intent.action) {
                "android.intent.action.VIEW_DOWNLOADS" -> Page(1, title = categories[1])
                "org.smartiscan.action.VIEW_TRASH" -> Page(BIN, title = "回收站")
                "org.smartiscan.action.VIEW_APPLICATIONS" -> Page(APPS, title = "应用管理")
                Intent.ACTION_SEARCH ->
                    Page(
                        SEARCH,
                        title = "搜索",
                        query = intent.getStringExtra("query")?.take(256).orEmpty(),
                    )
                else -> Page()
            }
        if (intent.action == Intent.ACTION_VIEW) {
            external()
            return
        }
        load({
            val jobs = getSystemService(JobScheduler::class.java)
            val component = ComponentName(this, Maintenance::class.java)
            if (jobs.getPendingJob(45) == null)
                jobs.schedule(JobInfo.Builder(45, component).setPeriodic(Store.DAY).build())
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"),
                true,
                change,
            )
            contentResolver.registerContentObserver(store.changes, false, change)
            Environment.isExternalStorageManager()
        }) {
            allowed = it
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (
            ::root.isInitialized &&
                intent.action != Intent.ACTION_VIEW &&
                root.childCount > 0 &&
                preview == null
        )
            load({ Environment.isExternalStorageManager() }) {
                allowed = it
                render()
            }
    }

    override fun onDestroy() {
        theme.removeListener(themeChanged)
        preview?.close()
        watchers.forEach { it.stopWatching() }
        contentResolver.unregisterContentObserver(change)
        handler.removeCallbacksAndMessages(null)
        thumbnails.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun go(next: Page) {
        history.add(page)
        page = next
        editing = false
        selected.clear()
        rows = emptyList()
        render()
    }

    private fun back() {
        if (preview != null) {
            preview?.close()
            preview = null
            if (intent.action == Intent.ACTION_VIEW && page.archive == null) finish() else render()
            return
        }
        if (editing) {
            editing = false
            selected.clear()
            render()
            return
        }
        if (history.isEmpty()) {
            finish()
            return
        }
        page = history.removeLast()
        rows = emptyList()
        render()
    }

    private fun render() {
        opening = false
        epoch++
        handler.removeCallbacks(refresh)
        root.removeAllViews()
        root.background = PageBackground.create(this)
        root.setPadding(0, 0, 0, 0)
        if (!allowed && page.archive == null) {
            if (intent.action == Intent.ACTION_VIEW && pending == null) return
            root.cell(label("需要存储空间访问权限", 40f, DARK, Gravity.CENTER), FILL, 150)
            root.cell(
                label("管理所有文件访问权限", 38f, Color.BLUE, Gravity.CENTER).apply {
                    setOnClickListener {
                        runCatching {
                                startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:" + packageName),
                                    )
                                )
                            }
                            .onFailure { tip("请在应用管理中授权") }
                    }
                },
                FILL,
                120,
            )
            return
        }
        val bar = TitleBar(this)
        bar.setTitle(page.title)
        if (page.archive == null) bar.getTitleView()?.gravity = Gravity.CENTER
        if (page.kind == FOLDER && history.size > 1 && page.archive == null) {
            val crumb = icon("crumb_left")
            val arrow = if (editing) null else icon("title_drop_icon")
            bar.getTitleView()?.apply {
                setCompoundDrawablePadding(p(15))
                setCompoundDrawablesWithIntrinsicBounds(crumb, null, arrow, null)
                setPadding(0, 0, 0, 0)
            }
        }
        root.cell(bar, FILL, 120)
        if (page.kind != HOME && !editing)
            bar.addLeftIcon("widget.titlebar.back").apply {
                contentDescription = "返回"
                setOnClickListener { back() }
            }
        bar.setOnLongClickListener {
            tools()
            true
        }
        bar.getTitleView()?.setOnLongClickListener {
            tools()
            true
        }
        when (page.kind) {
            HOME -> home()
            SETTINGS -> {
                val items = column().apply {
                    clipToPadding = false
                    setPadding(p(30), p(35), p(30), p(35))
                    cell(
                        ListItemSwitch(this@MainActivity).apply {
                            groupPosition = ListItem.GroupPosition.SINGLE
                            setTitle("推荐内容")
                            val prefs = getSharedPreferences("local", 0)
                            setChecked(prefs.getBoolean("recommend", true))
                            setOnCheckedChangeListener { _, enabled ->
                                prefs.edit().putBoolean("recommend", enabled).apply()
                            }
                        }
                    )
                }
                root.cell(ScrollView(this).apply {
                    overScrollMode = View.OVER_SCROLL_ALWAYS
                    addView(items)
                }, FILL, 0, 1f)
            }
            APPS -> apps()
            SEARCH -> search()
            else -> {
                if (page.kind == FOLDER && !editing) {
                    val paths = history.toList() + page
                    bar.getTitleView()?.apply {
                        if (paths.size <= 2) return@apply
                        setOnClickListener { v ->
                            popup(v, null, paths.map { it.title }, emptyList(), paths.lastIndex) { i
                                ->
                                while (history.size > i) page = history.removeLast()
                                render()
                            }
                        }
                    }
                }
                if (page.archive != null && !editing) {
                    bar.addRightView(
                        // FileBrowserFragment uses the highlight button. TitleBar includes
                        // its edge inset in the button background, unlike an icon or label.
                        SmallButton(this).apply {
                            buttonStyle = SmallButton.Style.HIGHLIGHT
                            // Leave room for four glyphs even when the theme has wider insets.
                            setPadding(p(30), paddingTop, p(30), paddingBottom)
                            text = "全部解压"
                            layoutParams = RelativeLayout.LayoutParams(p(218), p(120))
                            setOnClickListener { extract() }
                        }
                    )
                } else
                    bar.addRightView(
                        image(
                                if (editing) "standard_icon_cancel"
                                else "standard_icon_hignlight_multi_select",
                                if (editing) "取消" else "编辑",
                            )
                            .apply {
                                layoutParams = RelativeLayout.LayoutParams(p(90), p(90))
                                setOnClickListener {
                                    editing = !editing
                                    selected.clear()
                                    render()
                                }
                            }
                    )
                val info =
                    if (editing) selectionBar()
                    else {
                        searchBar(root, true)
                        null
                    }
                if (page.kind != BIN) {
                    val heading = FrameLayout(this)
                    heading.addView(
                        section(listOf("按文件名称排序", "按修改时间排序", "按文件大小排序", "按文件类型排序")[order]),
                        FILL, FILL,
                    )
                    heading.addView(image("search_bar_shadow").apply {
                        scaleType = ImageView.ScaleType.FIT_XY
                    }, FILL, p(38))
                    root.cell(heading, FILL, 75)
                }
                val box = FrameLayout(this)
                root.cell(box, FILL, 0, 1f)
                if (editing) toolbar() else if (pending != null) pasteBar()
                val here = page
                load({ list(here) }) { data ->
                    rows = data
                    selected.retainAll(rows.map { it.f }.toSet())
                    info?.text = selectionTitle()
                    if (editing) updateSelectionIcon()
                    display(box, data)
                }
            }
        }
    }

    private fun home() {
        val scroller =
            ScrollView(this).apply {
                isFillViewport = true
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalScrollBarEnabled = false
            }
        val body = column()
        scroller.addView(body)
        root.cell(scroller, FILL, 0, 1f)
        if (pending != null) pasteBar()
        fun fill(model: Home) {
            body.removeAllViews()
            searchBar(body, false)
            for ((i, v) in model.volumes.withIndex()) body.cell(
                homeRow(v.caption, v.free, if (i == 0) "icon_phone" else "icon_sdcard") {
                    go(Page(FOLDER, v.file, title = v.caption))
                },
                FILL,
                if (i == 0) 149 else 150,
            )
            body.cell(section("分类浏览"), FILL, 75)
            categories.forEachIndexed { i, c ->
                body.cell(
                    homeRow(c, model.counts[i].toString(), "icon_type_" + types[i]) {
                        go(Page(i, title = c))
                    },
                    FILL,
                    150,
                )
            }
            body.cell(
                image("listview_bottom_shadow").apply { scaleType = ImageView.ScaleType.FIT_XY },
                FILL,
                8,
            )
            body.cell(
                View(this).apply {
                    setOnLongClickListener {
                        tools()
                        true
                    }
                },
                FILL,
                0,
                1f,
            )
            body.minimumHeight = scroller.height + p(121)
            scroller.post { scroller.scrollTo(0, if (expanded) 0 else p(121)) }
        }
        scroller.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            body.minimumHeight = scroller.height + p(121)
        }
        scroller.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                expanded = scroller.scrollY < p(60)
                scroller.post { scroller.smoothScrollTo(0, if (expanded) 0 else p(121)) }
            }
            false
        }
        val fallback = Environment.getExternalStorageDirectory()
        fill(
            if (cache.volumes.isEmpty()) cache.copy(volumes = listOf(Volume(fallback, "全部文件", "")))
            else cache
        )
        load({
            val volumes =
                store.roots().mapIndexed { i, f ->
                    val total =
                        if (i == 0)
                            android.os.storage.StorageManager::class.java.let {
                                getSystemService(android.app.usage.StorageStatsManager::class.java)
                                    .getTotalBytes(android.os.storage.StorageManager.UUID_DEFAULT)
                            }
                        else f.totalSpace
                    Volume(
                        f,
                        if (i == 0) "全部文件" else f.name,
                        String.format(
                            Locale.ROOT,
                            "可用 %.2f GB / %.2f GB",
                            f.usableSpace / 1e9,
                            total / 1e9,
                        ),
                    )
                }
            val all = store.scan()
            store.updateRecent(all)
            val counts = IntArray(8)
            counts[0] = store.recent().size
            for (f in all) if (f.isFile) {
                if (matches(f, 1)) counts[1]++
                val kind = f.kind()
                if (kind in 2..7) counts[kind]++
            }
            Home(volumes, counts.toList())
        }) {
            cache = it
            fill(it)
            watch(it.volumes.map { v -> v.file })
        }
    }

    private fun watch(volumes: List<File>) {
        watchers.forEach { it.stopWatching() }
        watchers.clear()
        for (rootDir in volumes) for (dir in
            listOf(rootDir, File(rootDir, "Download"), File(rootDir, "Documents"))) {
            val watcher =
                object :
                    FileObserver(dir, CREATE or MOVED_TO or MOVED_FROM or DELETE or CLOSE_WRITE) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path != null && !path.startsWith('.')) {
                            handler.removeCallbacks(refresh)
                            handler.postDelayed(refresh, 550)
                        }
                    }
                }
            watchers.add(watcher)
            watcher.startWatching()
        }
    }

    private fun homeRow(caption: String, detail: String, key: String, click: () -> Unit) =
        column().apply {
            whiteRow()
            val row = line()
            row.translationY = p(1).toFloat()
            cell(row, FILL, 0, 1f)
            row.cell(
                image(key).apply { if (drawable == null) setImageResource(R.drawable.folder) },
                150,
                FILL,
            )
            row.cell(
                label(caption, 40f, color("label", 0xcc000000.toInt())).apply {
                    setPadding(0, 0, p(20), 0)
                },
                WRAP,
                54,
            )
            row.cell(
                label(
                    detail,
                    34f,
                    color("storage", 0x66000000),
                    Gravity.END or Gravity.CENTER_VERTICAL,
                ).apply {
                    // SimpleOneRowLayout centers the arrow with the text's compound drawable.
                    val arrow = icon("item_arrow")
                    if (arrow == null) setPadding(0, 0, p(72), 0)
                    else setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null)
                },
                0,
                91,
                1f,
            )
            cell(divider(), FILL, 2)
            setOnClickListener { click() }
            setOnLongClickListener {
                tools()
                true
            }
        }

    private fun matches(f: File, i: Int) =
        if (i == 1) f.path.contains("/Download/") else f.kind() == i

    private fun list(current: Page): List<Row> {
        val marks = store.colors()
        val bin = if (current.kind == BIN) store.trashEntries() else emptyMap()
        val files =
            when (current.kind) {
                FOLDER -> {
                    val path = requireNotNull(current.dir)
                    val volumes = store.roots()
                    require(
                        path.canonicalFile == path &&
                            (path.under(store.temp) || store.accessible(path, volumes))
                    )
                    if (current.archive == null)
                        children(path).filter { store.accessible(it, volumes) }
                    else children(path)
                }
                BIN -> bin.keys.toList()
                SEARCH ->
                    if (current.query.isBlank()) emptyList()
                    else store.scan(current.dir).filter { it.name.contains(current.query, true) }
                0 -> store.recent()
                else -> store.scan().filter { it.isFile && matches(it, current.kind) }
            }
        val request = intent.type
        val filters =
            if (picking) intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.take(128).orEmpty()
            else emptyList()
        val items =
            files
                .asSequence()
                .filter {
                    !it.name.startsWith('.') &&
                        it.canonicalFile == it &&
                        (!picking ||
                            it.isDirectory ||
                            ((request == null ||
                                ClipDescription.compareMimeTypes(it.mime, request)) &&
                                (filters.isEmpty() ||
                                    filters.any { filter ->
                                        ClipDescription.compareMimeTypes(it.mime, filter)
                                    })))
                }
                .take(20000)
                .map { f ->
                    val name = (bin[f] ?: f).name
                    val len = f.length()
                    val folder = f.isDirectory
                    val ext = (bin[f] ?: f).ext
                    val icon =
                        when {
                            folder -> "ic_folder_common"
                            ext == "7z" -> "sevenz"
                            ext in archives && ext != "rar" -> "zip"
                            ext in code -> "txt"
                            else -> ext
                        }
                    Row(
                        f,
                        folder,
                        name,
                        if (folder)
                            runCatching {
                                    java.nio.file.Files.newDirectoryStream(f.toPath())
                                        .use { it.asSequence().take(20001).count() }
                                        .toString()
                                }
                                .getOrDefault("")
                        else
                            android.text.format.Formatter.formatShortFileSize(this, len)
                                .replace("kB", "KB"),
                        len,
                        f.lastModified(),
                        icon,
                        marks[f.path],
                    )
                }
                .toList()
        if (current.kind == 0 || current.kind == BIN) return items
        val names = Collator.getInstance(Locale.CHINA)
        val sortBy = order
        val cmp =
            Comparator<Row> { a, b ->
                when (sortBy) {
                    1 -> b.date.compareTo(a.date)
                    2 -> b.length.compareTo(a.length)
                    3 -> a.f.ext.compareTo(b.f.ext)
                    else -> 0
                }.takeIf { it != 0 } ?: names.compare(a.name, b.name)
            }
        return items.sortedWith(
            compareByDescending<Row> { it.folder }.then(if (reverse) cmp.reversed() else cmp)
        )
    }

    private fun searchBar(parent: LinearLayout, sort: Boolean) {
        val strip =
            line().apply {
                setBackgroundColor(Color.WHITE)
                setPadding(p(15), 0, p(15), 0)
            }
        val field =
            line().apply {
                background = icon("search_field") ?: shape(0xfff5f5f5.toInt(), 38)
                setPadding(p(15), 0, 0, 0)
                cell(image("search_bar_left_icon").apply { scaleType = ImageView.ScaleType.FIT_XY }, 60, 75)
                cell(View(this@MainActivity), 15, 1)
                cell(
                    label("搜索文件或文件夹", 37.5f, 0x26000000),
                    0,
                    52,
                    1f,
                )
                setOnClickListener { go(Page(SEARCH, page.dir, page.archive, "搜索")) }
            }
        strip.cell(field, 0, 78, 1f)
        if (sort) {
            strip.cell(View(this), 15, 1)
            strip.cell(
                image("sorting_icon", "排序").apply {
                    icon("standard_icon_sort")?.let { setImageDrawable(it) }
                    setOnClickListener { v ->
                        popup(
                            v,
                            "排列方式",
                            sorts,
                            listOf(
                                "sort_menu_name_icon",
                                "sort_menu_creat_time_icon",
                                "sort_menu_size_icon",
                                "sort_menu_type_icon",
                            ),
                            order,
                        ) { i ->
                            reverse = if (order == i) !reverse else false
                            order = i
                            render()
                        }
                    }
                },
                90,
                90,
            )
        }
        parent.cell(strip, FILL, if (sort) 120 else 121)
    }

    private fun search() {
        val field =
            TextField(this).apply {
                hint = "搜索文件或文件夹"
                setSingleLine()
                filters = arrayOf(InputFilter.LengthFilter(256))
                setText(page.query)
            }
        val results = FrameLayout(this)
        root.cell(field, FILL, 120)
        root.cell(results, FILL, 0, 1f)
        val update = Runnable {
            if (!field.isAttachedToWindow && field.parent == null) return@Runnable
            val token = ++searchToken
            page = page.copy(query = field.text.toString())
            val target = page
            load({ list(target) }) {
                if (searchToken == token) {
                    rows = it
                    display(results, it)
                }
            }
        }
        field.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                    Unit

                override fun afterTextChanged(s: Editable?) {
                    handler.removeCallbacks(update)
                    handler.postDelayed(update, 240)
                }
            }
        )
        field.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    handler.removeCallbacks(update)
                }
            }
        )
        field.requestFocus()
        field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, 0) }
        update.run()
    }

    private fun display(box: FrameLayout, data: List<Row>) {
        box.removeAllViews()
        if (data.isEmpty()) {
            val empty = column().apply { gravity = Gravity.CENTER }
            val key =
                when (page.kind) {
                    BIN -> "tablet_emptyview_trash"
                    in 0..7 -> "emptyview_" + types[page.kind]
                    else -> "emptyview_file"
                }
            empty.cell(image(key), FILL, 330)
            empty.cell(
                label(
                    if (page.kind == BIN) "回收站为空"
                    else if (page.kind == SEARCH) "没有搜索结果" else "暂无文件",
                    38f,
                    GREY,
                    Gravity.CENTER,
                ),
                FILL,
                90,
            )
            empty.setOnLongClickListener {
                tools()
                true
            }
            box.addView(empty)
            return
        }
        val list =
            if (grid) GridView(this).apply { numColumns = 3 }
            else
                ListView(this).apply {
                    divider = null
                    dividerHeight = 0
                }
        if (list is ListView && page.kind != SEARCH) {
            icon("listview_bottom_shadow")?.let { shadow ->
                val footer = FrameLayout(this)
                footer.addView(View(this).apply { background = shadow }, FILL, p(8))
                list.addFooterView(footer, null, false)
            }
        }
        val gen = epoch
        val adapter =
            object : BaseAdapter() {
                override fun getCount() = data.size

                override fun getItem(position: Int) = data[position]

                override fun getItemId(position: Int) = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val r = data[position]
                    val file = r.f
                    val holder = FrameLayout(this@MainActivity)
                    holder.layoutParams = AbsListView.LayoutParams(FILL, p(if (grid) 300 else 150))
                    val row = if (grid) column() else line()
                    row.whiteRow()
                    val picture =
                        image(
                            if (editing) {
                                if (file in selected) "checkbox_checked" else "check_box_off"
                            } else r.icon
                        )
                    if (editing && file in selected) {
                        icon("red_check_box")?.let { picture.setImageDrawable(it) }
                    }
                    if (!editing && picture.drawable == null)
                        picture.setImageDrawable(
                            icon("document_default") ?: getDrawable(R.drawable.folder)
                        )
                    if (editing && picture.drawable == null)
                        picture.setImageResource(
                            if (file in selected) android.R.drawable.checkbox_on_background
                            else android.R.drawable.checkbox_off_background
                        )
                    val photo = !editing && file.kind() == 2 && !r.folder && page.kind != BIN
                    val photoFrame = if (photo && !grid) icon("thumbnail_frame") else null
                    if (photo) {
                        picture.addOnAttachStateChangeListener(
                            object : View.OnAttachStateChangeListener {
                                override fun onViewDetachedFromWindow(v: View) = Unit

                                override fun onViewAttachedToWindow(v: View) {
                                    v.removeOnAttachStateChangeListener(this)
                                    if (!thumbnails.isShutdown)
                                        thumbnails.execute {
                                            val bmp =
                                                runCatching {
                                                        thumbnail(store.readable(file), p(400))
                                                    }
                                                    .getOrNull()
                                            if (bmp != null)
                                                handler.post {
                                                    if (epoch == gen && picture.isAttachedToWindow) {
                                                        picture.setImageBitmap(bmp)
                                                        // Draw the frame only around a decoded image. A
                                                        // damaged image keeps its file-type thumbnail.
                                                        if (photoFrame != null) {
                                                            picture.setPadding(p(4), p(4), p(4), p(4))
                                                            picture.cropToPadding = true
                                                            picture.foreground = photoFrame
                                                        }
                                                    }
                                                }
                                        }
                                }
                            }
                        )
                    }
                    if (grid) row.cell(picture, FILL, 180)
                    else {
                        val frame = FrameLayout(this@MainActivity)
                        val side =
                            if (editing) p(108)
                            else if (photoFrame != null) p(108)
                            else if (r.icon == "png" || file.kind() == 2) p(100) else p(108)
                        if (!editing && !r.folder)
                            picture.scaleType =
                                if (file.kind() == 2) ImageView.ScaleType.CENTER_CROP
                                else ImageView.ScaleType.FIT_CENTER
                        frame.addView(picture, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
                        row.cell(frame, 149, FILL)
                    }
                    val texts =
                        column().apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(p(5), 0, p(15), 0)
                        }
                    val align = if (grid) Gravity.CENTER else Gravity.CENTER_VERTICAL
                    texts.cell(
                        label(r.name, if (grid) 34f else if (r.folder) 45f else 40f, DARK, align),
                        if (grid) FILL else WRAP,
                        if (r.folder) 64 else 54,
                    )
                    if (!r.folder || grid) {
                        texts.cell(View(this@MainActivity), FILL, 5)
                        texts.cell(label(r.size, 34f, GREY, align), if (grid) FILL else WRAP, 46)
                    }
                    if (grid) row.cell(texts, FILL, 120) else row.cell(texts, 0, FILL, 1f)
                    r.tag?.let { mark ->
                        val dot =
                            View(this@MainActivity).apply {
                                background = shape(markColor(mark), 15)
                                contentDescription = markNames[mark] + "标记"
                            }
                        if (grid)
                            holder.addView(
                                dot,
                                FrameLayout.LayoutParams(p(30), p(30), Gravity.END).apply {
                                    topMargin = p(16)
                                    marginEnd = p(16)
                                },
                            )
                        else {
                            row.cell(dot, 30, 30)
                            row.cell(View(this@MainActivity), 20, 1)
                        }
                    }
                    if (!grid && r.folder) {
                        row.cell(label(r.size, 34f, GREY), WRAP, FILL)
                        row.cell(image("item_arrow"), 72, FILL)
                    }
                    if (!editing && !grid && page.archive == null && page.kind != BIN && !picking)
                        swipe(holder, row, file)
                    holder.addView(
                        row,
                        if (grid) 0 else holder.childCount,
                        FrameLayout.LayoutParams(FILL, FILL),
                    )
                    holder.addView(divider(), FrameLayout.LayoutParams(FILL, p(2), Gravity.BOTTOM))
                    row.setOnClickListener {
                        when {
                            row.translationX > 0 ->
                                row.animate().translationX(0f).setDuration(180).start()
                            editing -> {
                                if (picking && r.folder) {
                                    go(Page(FOLDER, file, page.archive, r.name))
                                    return@setOnClickListener
                                }
                                if (!selected.remove(file)) {
                                    if (
                                        picking &&
                                            !intent.getBooleanExtra(
                                                Intent.EXTRA_ALLOW_MULTIPLE,
                                                false,
                                            )
                                    )
                                        selected.clear()
                                    if (selected.size < selectionLimit()) selected.add(file)
                                    else tip("一次最多选择 ${selectionLimit()} 项")
                                }
                                updateSelectionIcon()
                                notifyDataSetChanged()
                                root.findViewWithTag<TextView>("count")?.text = selectionTitle()
                            }
                            page.kind == BIN -> binMenu(listOf(file))
                            r.folder -> go(Page(FOLDER, file, page.archive, r.name))
                            picking -> give(listOf(file))
                            else -> open(file, data)
                        }
                    }
                    row.setOnLongClickListener { v ->
                        if (page.archive != null || page.kind == BIN || editing || picking)
                            return@setOnLongClickListener false
                        val pos = IntArray(2)
                        v.getLocationOnScreen(pos)
                        popup(
                            v,
                            null,
                            listOf("分享", "剪切", "复制", "删除", "压缩", "重命名", "文件信息"),
                            listOf(
                                "menu_share",
                                "menu_move",
                                "menu_copy",
                                "menu_delete",
                                "menu_zip_unzip",
                                "menu_rename",
                                "menu_folder_info",
                            ),
                            x = v.getTag(R.id.touch_x) as? Int ?: p(300),
                            y = pos[1] + v.height / 2,
                        ) { idx ->
                            action(
                                listOf(file),
                                listOf("分享", "移动", "复制", "删除", "压缩", "重命名", "文件信息")[idx],
                            )
                        }
                        true
                    }
                    return holder
                }
            }
        list.adapter = adapter
        box.addView(list)
    }

    private fun swipe(holder: FrameLayout, row: View, file: File) {
        val under =
            line().apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setBackgroundColor(0xffededed.toInt())
                setPadding(p(20), 0, 0, 0)
            }
        buttons.forEachIndexed { i, key ->
            under.cell(
                image("ic_file_" + key, operations[i]).apply {
                    setOnClickListener { action(listOf(file), operations[i]) }
                },
                110,
                FILL,
            )
        }
        holder.addView(under, FrameLayout.LayoutParams(p(590), FILL))
        var start = 0f
        var initial = 0f
        var moving = false
        row.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    start = e.rawX
                    initial = v.translationX
                    moving = false
                    v.setTag(R.id.touch_x, start.toInt())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - start) > p(24)) {
                        moving = true
                        v.cancelLongPress()
                        v.parent.requestDisallowInterceptTouchEvent(true)
                        v.translationX = (initial + e.rawX - start).coerceIn(0f, p(590).toFloat())
                    }
                }
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_UP ->
                    if (moving) {
                        under.importantForAccessibility =
                            if (v.translationX > p(295)) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        v.isPressed = false
                        v.animate()
                            .translationX(if (v.translationX > p(295)) p(590).toFloat() else 0f)
                            .setDuration(180)
                            .start()
                        return@setOnTouchListener true
                    }
            }
            false
        }
    }

    private fun selectionTitle() = "已选择项 ( " + selected.size + " / " + rows.size + " )"

    private fun selectionLimit() = when {
        !picking -> 1024
        intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) -> MAX_GRANTS
        else -> 1
    }

    private fun selectable() =
        rows.asSequence().filter { !picking || !it.folder }.take(selectionLimit()).map { it.f }.toList()

    private fun updateSelectionIcon() {
        val all = selected.isNotEmpty() && selected.size == selectable().size
        root
            .findViewWithTag<ImageView>("selectAll")
            ?.setImageDrawable(
                icon(if (all) "checkbox_checked_all" else "checkbox_unchecked_all")
                    ?: getDrawable(
                        if (all) android.R.drawable.checkbox_on_background
                        else android.R.drawable.checkbox_off_background
                    )
            )
    }

    private fun selectionBar(): TextView {
        val line = line().apply { setBackgroundColor(Color.WHITE) }
        line.cell(View(this), 30, 1)
        line.cell(
            image(
                    if (selected.isNotEmpty() && selected.size == selectable().size) "checkbox_checked_all"
                    else "checkbox_unchecked_all",
                    "全选",
                )
                .apply {
                    tag = "selectAll"
                    setOnClickListener {
                        val available = selectable()
                        if (selected.size == available.size) selected.clear()
                        else {
                            selected.clear()
                            selected.addAll(available)
                            if (rows.count { !picking || !it.folder } > selectionLimit())
                                tip("一次最多选择 ${selectionLimit()} 项")
                        }
                        render()
                    }
                },
            90,
            90,
        )
        line.cell(View(this), 28, 1)
        line.cell(divider(), 2, 47)
        line.cell(View(this), 30, 1)
        val info = label(selectionTitle(), 38f, GREY).apply { tag = "count" }
        line.cell(info, WRAP)
        root.cell(line, FILL, 120)
        return info
    }

    private fun toolbar() {
        val bar =
            line().apply {
                setBackgroundColor(Color.WHITE)
                elevation = p(6).toFloat()
            }
        if (page.kind == BIN || picking) {
            val labels = if (picking) listOf("确定") else listOf("恢复", "彻底删除", "清空回收站")
            labels.forEachIndexed { i, t ->
                bar.cell(
                    label(t, 38f, DARK, Gravity.CENTER).apply {
                        setOnClickListener {
                            if (!picking && i == 2) {
                                clearBin()
                                return@setOnClickListener
                            }
                            val files = selected.toList()
                            if (files.isEmpty()) tip("请选择文件")
                            else if (picking) give(files) else binAction(files, i == 0)
                        }
                    },
                    0,
                    FILL,
                    1f,
                )
            }
        } else
            buttons.forEachIndexed { i, b ->
                bar.cell(
                    image("ic_file_" + b, operations[i]).apply {
                        setOnClickListener {
                            if (selected.isEmpty()) tip("请选择文件")
                            else action(selected.toList(), operations[i])
                        }
                    },
                    0,
                    FILL,
                    1f,
                )
            }
        root.cell(bar, FILL, 120)
    }

    private fun pasteBar() {
        val bar = line().apply { setBackgroundColor(Color.WHITE) }
        bar.cell(
            label("取消", 38f, GREY, Gravity.CENTER).apply {
                setOnClickListener {
                    pending = null
                    render()
                }
            },
            0,
            FILL,
            1f,
        )
        bar.cell(
            label("粘贴", 38f, 0xff3787ff.toInt(), Gravity.CENTER).apply {
                setOnClickListener {
                    val dest = page.dir
                    if (dest == null || page.archive != null) tip("请选择目标文件夹")
                    else
                        pending?.let {
                            pending = null
                            start(it.first, it.second, dest)
                        }
                }
            },
            0,
            FILL,
            1f,
        )
        root.cell(bar, FILL, 120)
    }

    private fun start(task: Task, files: List<File>, target: File? = null) {
        if (
            files.size > (if (task == Task.EXTRACT) 4096 else 1024) ||
                files.sumOf { it.path.length } > 100000
        ) {
            tip("一次选择的文件过多")
            return
        }
        if (
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED && !getPreferences(0).getBoolean("asked", false)
        ) {
            getPreferences(0).edit().putBoolean("asked", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 45)
        }
        val request =
            Intent(this, TransferService::class.java)
                .setAction(task.name)
                .putStringArrayListExtra("files", ArrayList(files.map { it.path }))
                .putExtra("target", target?.path)
        runCatching { startForegroundService(request) }.onFailure { tip("无法启动文件操作") }
        editing = false
        selected.clear()
        render()
    }

    private fun clearBin() {
        if (rows.isEmpty()) tip("回收站为空")
        else ask("清空回收站", "清空后无法恢复，确定清空回收站？") { start(Task.CLEAR, emptyList()) }
    }

    private fun binMenu(files: List<File>) =
        menu("请选择操作", listOf("恢复", "彻底删除")) { binAction(files, it == 0) }

    private fun binAction(files: List<File>, restore: Boolean) {
        if (restore) start(Task.RESTORE, files)
        else ask("彻底删除", "删除后无法恢复，确定删除所选文件？") { start(Task.ERASE, files) }
    }

    private fun markColor(i: Int) = color("mark_" + i, palette[i].toInt())

    private fun action(files: List<File>, op: String) {
        val f = files.first()
        when (op) {
            "移动",
            "复制" -> {
                pending = (if (op == "移动") Task.MOVE else Task.COPY) to files
                editing = false
                selected.clear()
                render()
                tip("请选择目标文件夹")
            }
            "分享" -> give(files, true)
            "删除" -> ask("移至回收站", "所选文件将在 30 天后自动删除。确认移至回收站？") { start(Task.BIN, files) }
            "更多" -> {
                val choices =
                    if (files.size == 1) listOf("复制", "压缩", "重命名", "颜色标记", "文件信息")
                    else listOf("复制", "压缩", "颜色标记")
                menu("请选择操作", choices) { action(files, choices[it]) }
            }
            "压缩" ->
                prompt("压缩为 ZIP", f.nameWithoutExtension + ".zip") { s ->
                    val name = if (s.endsWith(".zip", true)) s else s + ".zip"
                    start(Task.ZIP, files, File(f.parentFile, name))
                }
            "重命名" ->
                prompt("重命名", f.name) { s ->
                    load({
                        val dest = store.shared(requireNotNull(f.parentFile).child(s))
                        check(!dest.exists())
                        java.nio.file.Files.move(store.shared(f).toPath(), dest.toPath())
                        store.relocate(f, dest)
                    }) {
                        editing = false
                        selected.clear()
                        render()
                    }
                }
            "颜色标记" -> {
                val body = column()
                val dlg =
                    AlertDialog.Builder(this)
                        .setTitle("选择颜色标记")
                        .setView(body)
                        .setNegativeButton("取消", null)
                        .create()
                fun set(i: Int) {
                    dlg.dismiss()
                    load({ store.mark(files, i) }) {
                        editing = false
                        selected.clear()
                        render()
                    }
                }
                repeat(2) { lineIndex ->
                    val line = line()
                    body.cell(line, FILL, 142)
                    repeat(4) { pos ->
                        val i = lineIndex * 4 + pos
                        val frame =
                            FrameLayout(this).apply {
                                contentDescription = markNames[i]
                                setOnClickListener { set(i) }
                            }
                        frame.addView(
                            View(this).apply { background = shape(markColor(i), 36) },
                            FrameLayout.LayoutParams(p(72), p(72), Gravity.CENTER),
                        )
                        line.cell(frame, 0, FILL, 1f)
                    }
                }
                body.cell(
                    label("取消标记", 38f, GREY, Gravity.CENTER).apply {
                        setOnClickListener { set(-1) }
                    },
                    FILL,
                    110,
                )
                dlg.show()
            }
            "文件信息" ->
                load({
                    val file = store.shared(f)
                    file.path +
                        "\n" +
                        file.length() +
                        " 字节\n" +
                        java.text.DateFormat.getDateTimeInstance()
                            .format(java.util.Date(file.lastModified()))
                }) {
                    AlertDialog.Builder(this)
                        .setTitle("文件信息")
                        .setMessage(it)
                        .setPositiveButton("确定", null)
                        .show()
                }
        }
    }

    private fun tools() {
        if (picking || page.archive != null) return
        val choices = buildList {
            if (page.kind == FOLDER) add("新建文件夹")
            if (page.kind == BIN) add("清空回收站")
            if (page.kind != HOME) add(if (grid) "列表视图" else "网格视图")
            addAll(listOf("回收站", "应用管理", "网络邻居", "设置"))
        }
        menu("请选择操作", choices) { i ->
            when (choices[i]) {
                "新建文件夹" ->
                    prompt("新建文件夹", "") { name ->
                        load({
                            check(store.shared(requireNotNull(page.dir).child(name)).mkdir())
                        }) {
                            render()
                        }
                    }
                "网格视图",
                "列表视图" -> {
                    grid = !grid
                    render()
                }
                "清空回收站" -> clearBin()
                "回收站" -> go(Page(BIN, title = "回收站"))
                "应用管理" -> go(Page(APPS, title = "应用管理"))
                "网络邻居" -> tip("暂不支持连接共享文件夹")
                "设置" -> go(Page(SETTINGS, title = "设置"))
            }
        }
    }

    private fun apps() {
        load({
            packageManager
                .queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                    0,
                )
                .distinctBy { it.activityInfo.packageName }
                .take(2000)
                .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
                .sortedBy { it.first }
        }) { data ->
            val list = ListView(this)
            list.adapter =
                object : BaseAdapter() {
                    override fun getCount() = data.size

                    override fun getItem(position: Int) = data[position]

                    override fun getItemId(position: Int) = position.toLong()

                    override fun getView(
                        position: Int,
                        convertView: View?,
                        parent: ViewGroup,
                    ): View {
                        val (title, pkg) = data[position]
                        return ListItemText(this@MainActivity).apply {
                            setTitle(title)
                            setSummary(pkg)
                            setOnClickListener {
                                ask("卸载应用", "是否卸载“" + title + "”？") {
                                    launch(
                                        Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg))
                                    )
                                }
                            }
                        }
                    }
                }
            root.cell(list, FILL, 0, 1f)
        }
    }

    private fun launch(i: Intent) {
        runCatching { startActivity(i) }.onFailure { tip("没有可打开此文件的应用") }
    }

    private fun give(files: List<File>, share: Boolean = false) {
        val limit = if (share) MAX_GRANTS else selectionLimit()
        if (files.size !in 1..limit) {
            tip(if (limit == 1) "请选择单个文件" else "一次最多选择 $limit 项")
            return
        }
        load({
            require(files.all { it.isFile })
            files.map { store.grant(it) }
        }) { uris ->
            val type = if (files.size == 1) files[0].mime else "*/*"
            val clip = ClipData("文件", arrayOf(type), ClipData.Item(uris[0]))
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            val result =
                Intent().apply {
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            if (share) {
                result.type = type
                if (files.size == 1)
                    result.setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else
                    result
                        .setAction(Intent.ACTION_SEND_MULTIPLE)
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                launch(Intent.createChooser(result, "分享"))
            } else {
                if (files.size == 1) result.setDataAndType(uris[0], type)
                setResult(RESULT_OK, result)
                finish()
            }
        }
    }

    private fun showPreview(file: File) {
        epoch++
        handler.removeCallbacks(refresh)
        preview = Preview(this, root, file) { back() }.also { it.show() }
    }

    private fun open(f: File, displayed: List<Row> = emptyList()) {
        if (f.ext in archives && page.archive != null) {
            tip("不支持嵌套打开压缩包")
            return
        }
        if (opening) return
        opening = true
        load({
            store.readable(f)
            store.record(f)
            if (f.ext in archives) {
                Archive.load(this)
                val dst = store.workspace()
                check(Archive.unpack(f.path, dst.path))
                dst
            } else null
        }) { dest ->
            opening = false
            when {
                dest != null -> go(Page(FOLDER, dest, f, f.name))
                // Only ordinary browser taps can add the current list to a VIEW request.
                // Incoming VIEWs and extracted archive entries stay in the local preview.
                f.kind() == 2 && !picking && intent.action != Intent.ACTION_VIEW &&
                    page.archive == null -> openImage(f, displayed)
                f.kind() in 3..4 && !picking -> {
                    val player = if (f.kind() == 4) "org.smartiscan.video" else "org.smartiscan.music"
                    opening = true
                    load({ store.grant(f) }) { uri ->
                        opening = false
                        val view = Intent(Intent.ACTION_VIEW)
                            .setPackage(player)
                            .setDataAndType(uri, f.mime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try {
                            startActivity(view)
                            if (intent.action == Intent.ACTION_VIEW && page.archive == null) finish()
                        } catch (_: ActivityNotFoundException) {
                            showPreview(f)
                        } catch (_: SecurityException) {
                            showPreview(f)
                        }
                    }
                }
                f.ext == "pdf" || f.ext in code || f.mime.startsWith("text/") ||
                    f.kind() in 2..4 -> showPreview(f)
                else ->
                    load({ store.grant(f) }) { uri ->
                        val i =
                            Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, f.mime)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (f.ext == "apk") i.setPackage("org.smartiscan.packageinstaller")
                        launch(i)
                    }
            }
        }
    }

    private fun openImage(file: File, displayed: List<Row>) {
        opening = true
        load({
            val uri = store.grant(file)
            val single = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, file.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val multi = try {
                val target = preferredImageGallery(this, single)
                if (target == null) null
                else {
                    val ordered = displayed.asSequence()
                        .filter { !it.folder && it.f.mime.startsWith("image/") }
                        .map { it.f }
                        .toList()
                    val window = imageViewWindow(ordered, file, MAX_GRANTS) { nearby ->
                        try {
                            store.readable(nearby).let { it.isFile && it.canRead() }
                        } catch (_: IOException) {
                            false
                        } catch (_: SecurityException) {
                            false
                        } catch (_: IllegalArgumentException) {
                            false
                        }
                    }
                    val images = window.map { if (it == file) uri else store.grant(it) }
                    imageListIntent(single, target, images)?.takeIf {
                        preferredImageGallery(this, single) == target
                    }
                }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: android.database.sqlite.SQLiteException) {
                null
            }
            single to multi
        }) { (single, multi) ->
            opening = false
            if (multi != null) {
                val options = ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                try {
                    startActivity(multi, options)
                    return@load
                } catch (_: ActivityNotFoundException) {
                    // The vetted target disappeared. Re-run ordinary Android resolution.
                } catch (_: SecurityException) {
                    // The single-image intent never contains the neighbour URI grants.
                }
            }
            try {
                startActivity(single)
            } catch (_: ActivityNotFoundException) {
                showPreview(file)
            } catch (_: SecurityException) {
                showPreview(file)
            }
        }
    }

    private fun extract() {
        val dir = page.dir ?: return
        val archive = page.archive ?: return
        load({ children(dir, 4096) to archive.under(store.temp) }) { (files, external) ->
            if (files.isEmpty()) tip("压缩包为空")
            else {
                pending = Task.EXTRACT to files
                while (page.archive != null && history.isNotEmpty()) page = history.removeLast()
                if (external) {
                    history.clear()
                    page = Page()
                    intent = Intent(Intent.ACTION_MAIN)
                }
                render()
                tip("请选择解压位置")
            }
        }
    }

    private fun external() {
        val uri = intent.data
        if (
            uri == null ||
                uri.scheme != "content" ||
                (uri.authority == "org.smartiscan.filemanager.files" &&
                    (initialCaller.uid != android.os.Process.myUid() ||
                        intent.type?.startsWith("image/") != true)) ||
                intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0
        ) {
            tip("无法读取文件")
            finish()
            return
        }
        val mime = intent.type.orEmpty()
        load({
            allowed = Environment.isExternalStorageManager()
            // The user selected our own viewer. Resolve only a live grant from this app.
            if (uri.authority == "org.smartiscan.filemanager.files") {
                return@load store.resolve(uri).also { require(it.kind() == 2) }
            }
            val suffix =
                when (mime) {
                    "application/x-7z-compressed" -> "7z"
                    "application/x-rar-compressed",
                    "application/vnd.rar" -> "rar"
                    "application/zip",
                    "application/x-zip-compressed" -> "zip"
                    "application/x-tar" -> "tar"
                    "application/gzip" -> "gz"
                    "application/pdf" -> "pdf"
                    else -> {
                        require(
                            mime.substringBefore('/') in setOf("text", "image", "video", "audio")
                        )
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "txt"
                    }
                }
            val raw =
                contentResolver
                    .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            val title =
                runCatching { leaf(raw.orEmpty()).substringBeforeLast('.').take(46) }.getOrNull()
                    ?: "文件"
            val folder = store.workspace()
            check(folder.mkdir())
            val file = folder.child(title + "." + suffix)
            try {
                requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { input.pump(it, 96L shl 20) }
                }
                require(
                    file.ext == "pdf" ||
                        file.ext in archives ||
                        file.ext in code ||
                        file.mime.startsWith("text/") ||
                        file.kind() in 2..4
                )
                file
            } catch (e: Exception) {
                folder.deleteRecursively()
                throw e
            }
        }) { file ->
            open(file)
        }
    }
}
