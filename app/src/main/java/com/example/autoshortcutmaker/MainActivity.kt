package com.example.autoshortcutmaker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val customIcons = mutableListOf<CustomIconEntry>()
    private val appIconCache = mutableMapOf<String, Bitmap>()
    private val appForegroundCache = mutableMapOf<String, Bitmap>()
    private val matchedIconByPackage = mutableMapOf<String, CustomIconEntry>()

    private var autoPinQueue: ArrayDeque<String> = ArrayDeque()
    private var isAutoPinRunning: Boolean = false

    private val batchIconsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uris = extractUrisFromIntent(result.data)
        if (uris.isNotEmpty()) {
            importUrisInternal(uris)
            notifyWebRefresh()
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null

        val uris: Array<Uri>? = when {
            result.resultCode != Activity.RESULT_OK -> null
            result.data?.clipData != null -> {
                val clip = result.data!!.clipData!!
                Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            }
            result.data?.data != null -> arrayOf(result.data!!.data!!)
            else -> null
        }

        if (!uris.isNullOrEmpty()) {
            importUrisInternal(uris)
            notifyWebRefresh()
        }

        callback?.onReceiveValue(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scanGalleryAutomatically()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    ensureGalleryIconsScanned()
                    notifyWebRefresh()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    val intent = createMultiImagePickerIntent()
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Выберите иконки за раз"))
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (isAutoPinRunning) {
            webView.postDelayed({ processNextAutoPin() }, 350L)
        }
    }

    private fun createMultiImagePickerIntent(): Intent {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
    }

    private fun openBatchIconPicker() {
        val intent = createMultiImagePickerIntent()
        batchIconsLauncher.launch(Intent.createChooser(intent, "Выберите все иконки за раз"))
    }

    private fun extractUrisFromIntent(data: Intent?): Array<Uri> {
        if (data == null) return emptyArray()
        val list = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { list.add(it) }
            }
        }
        data.data?.let { single ->
            if (single !in list) list.add(single)
        }
        return list.toTypedArray()
    }

    private fun notifyWebRefresh() {
        webView.post {
            webView.evaluateJavascript("if (window.refreshAll) window.refreshAll();", null)
        }
    }

    private fun ensureGalleryIconsScanned() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            scanGalleryAutomatically()
        } else {
            mediaPermissionLauncher.launch(permission)
        }
    }

    private fun scanGalleryAutomatically(limit: Int = 200): Int {
        val uris = mutableListOf<Uri>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                if (idCol >= 0) {
                    while (cursor.moveToNext() && uris.size < limit) {
                        val id = cursor.getLong(idCol)
                        val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        val bmp = decodeBitmapFromUri(uri) ?: continue
                        val ratio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
                        if (ratio in 0.75f..1.35f || name.isNotBlank()) {
                            addIconBitmap(bmp, name.ifBlank { "gallery_$id" })
                            uris.add(uri)
                        } else {
                            bmp.recycle()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (uris.isNotEmpty()) {
            rematchAllApps()
            notifyWebRefresh()
        }
        return uris.size
    }

    private fun addIconBitmap(bmp: Bitmap, rawName: String) {
        val normName = IconMatcher.normalizeKey(rawName.substringBeforeLast('.'))
        if (customIcons.any { it.normalizedName == normName && normName.isNotBlank() }) {
            bmp.recycle()
            return
        }
        val (shapeSig, edgeSig) = IconMatcher.buildForegroundSignatures(bmp)
        customIcons.add(
            CustomIconEntry(
                id = UUID.randomUUID().toString(),
                normalizedName = normName,
                bitmap = bmp,
                shapeSignature = shapeSig,
                edgeSignature = edgeSig
            )
        )
    }

    fun colorToHex(colorInt: Int): String {
        val unsignedLong = colorInt.toLong() and 0xFFFFFFFFL
        return java.lang.Long.toHexString(unsignedLong).padStart(8, '0')
    }

    private fun drawableToCleanBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 192
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 192
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun extractForegroundBitmap(drawable: Drawable): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable) {
            val fg = drawable.foreground
            if (fg != null) {
                return drawableToCleanBitmap(fg)
            }
        }
        return drawableToCleanBitmap(drawable)
    }

    private fun bitmapToBase64Png(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun decodeBitmapFromUri(uri: Uri): Bitmap? {
        return try {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)?.let { raw ->
                    IconMatcher.prepareCustomIcon(raw, 192)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        val last = uri.lastPathSegment ?: "icon"
        return last.substringAfterLast('/').substringAfterLast(':')
    }

    private fun importUrisInternal(uris: Array<Uri>): Int {
        var added = 0
        for (uri in uris) {
            val bmp = decodeBitmapFromUri(uri) ?: continue
            val rawName = resolveDisplayName(uri)
            addIconBitmap(bmp, rawName)
            added++
        }
        if (added > 0) {
            rematchAllApps()
        }
        return added
    }

    private fun loadLaunchableApps(): List<AppItem> {
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = packageManager.queryIntentActivities(mainIntent, 0)
        return resolveInfos
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = info.loadLabel(packageManager)?.toString() ?: pkg
                val rawDrawable by lazy { info.loadIcon(packageManager) }
                val iconBmp = appIconCache.getOrPut(pkg) {
                    drawableToCleanBitmap(rawDrawable)
                }
                val fgBmp = appForegroundCache.getOrPut(pkg) {
                    extractForegroundBitmap(rawDrawable)
                }
                AppItem(packageName = pkg, label = label, icon = iconBmp, foregroundIcon = fgBmp)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun rematchAllApps() {
        matchedIconByPackage.clear()
        val usedIds = mutableSetOf<String>()
        val apps = loadLaunchableApps()

        for (app in apps) {
            val match = IconMatcher.matchIconForApp(
                packageName = app.packageName,
                appLabel = app.label,
                appIcon = app.foregroundIcon,
                candidates = customIcons,
                usedIconIds = usedIds
            )
            if (match != null) {
                matchedIconByPackage[app.packageName] = match
            }
        }
    }

    private fun createPinnedShortcut(packageName: String, customLabel: String?): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            return false
        }
        val apps = loadLaunchableApps()
        val app = apps.firstOrNull { it.packageName == packageName } ?: return false
        val label = customLabel?.takeIf { it.isNotBlank() } ?: app.label

        val chosenBitmap = matchedIconByPackage[packageName]?.bitmap ?: app.icon
        val cleanBitmap = chosenBitmap.copy(Bitmap.Config.ARGB_8888, false)

        val proxyIntent = Intent(this, LaunchProxyActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(LaunchProxyActivity.EXTRA_TARGET_PACKAGE, packageName)
        }

        val shortcutId = "shortcut_${packageName}_${UUID.randomUUID()}"
        val shortcutInfo = ShortcutInfoCompat.Builder(this, shortcutId)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithBitmap(cleanBitmap))
            .setIntent(proxyIntent)
            .build()

        return ShortcutManagerCompat.requestPinShortcut(this, shortcutInfo, null)
    }

    private fun startAutoPinSequence(): Int {
        val packages = matchedIconByPackage.keys.toList()
        if (packages.isEmpty()) return 0
        autoPinQueue = ArrayDeque(packages)
        isAutoPinRunning = true
        processNextAutoPin()
        return packages.size
    }

    private fun processNextAutoPin() {
        if (!isAutoPinRunning) return
        val nextPkg = autoPinQueue.removeFirstOrNull()
        if (nextPkg == null) {
            isAutoPinRunning = false
            return
        }
        createPinnedShortcut(nextPkg, null)
    }

    private data class AppItem(
        val packageName: String,
        val label: String,
        val icon: Bitmap,
        val foregroundIcon: Bitmap
    )

    inner class Bridge {
        @JavascriptInterface
        fun getAppsJson(): String {
            val apps = loadLaunchableApps()
            val arr = JSONArray()
            for (app in apps) {
                val matched = matchedIconByPackage[app.packageName]
                val previewBitmap = matched?.bitmap ?: app.icon
                val obj = JSONObject().apply {
                    put("packageName", app.packageName)
                    put("label", app.label)
                    put("matchedIconId", matched?.id ?: JSONObject.NULL)
                    put("matchedIconName", matched?.normalizedName ?: JSONObject.NULL)
                    put("iconBase64", bitmapToBase64Png(previewBitmap))
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun pickIconsBatch() {
            runOnUiThread {
                openBatchIconPicker()
            }
        }

        @JavascriptInterface
        fun autoScanGallery(): Int {
            return runOnUiThreadResult {
                ensureGalleryIconsScanned()
                matchedIconByPackage.size
            }
        }

        @JavascriptInterface
        fun importIconsFromUris(urisJson: String): String {
            val arr = JSONArray(urisJson)
            val uris = (0 until arr.length())
                .mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                .map { Uri.parse(it) }
                .toTypedArray()
            return importUrisInternal(uris).toString()
        }

        @JavascriptInterface
        fun assignIconToApp(packageName: String, iconId: String?): Boolean {
            if (iconId.isNullOrBlank()) {
                matchedIconByPackage.remove(packageName)
                return true
            }
            val icon = customIcons.firstOrNull { it.id == iconId } ?: return false
            matchedIconByPackage[packageName] = icon
            return true
        }

        @JavascriptInterface
        fun getCustomIconsJson(): String {
            val arr = JSONArray()
            for (icon in customIcons) {
                arr.put(
                    JSONObject().apply {
                        put("id", icon.id)
                        put("name", icon.normalizedName)
                        put("iconBase64", bitmapToBase64Png(icon.bitmap))
                    }
                )
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun pinShortcut(packageName: String, customLabel: String?): Boolean {
            return runOnUiThreadResult {
                createPinnedShortcut(packageName, customLabel)
            }
        }

        @JavascriptInterface
        fun pinAllMatchedShortcuts(): Int {
            return runOnUiThreadResult {
                startAutoPinSequence()
            }
        }
    }

    private fun <T> runOnUiThreadResult(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return block()
        }
        var result: T? = null
        val lock = Object()
        runOnUiThread {
            result = block()
            synchronized(lock) { lock.notify() }
        }
        synchronized(lock) {
            lock.wait()
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
