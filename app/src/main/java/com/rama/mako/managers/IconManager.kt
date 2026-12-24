package com.rama.mako.managers

import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import android.util.Xml
import com.rama.bohio.managers.ThemeManager
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

class IconManager(
    private val context: Context,
    private val appsProvider: AppsProvider
) {

    companion object {
        private const val MONOCHROME_SCALE = 1.5f
        private const val MIN_CACHE_KB = 8192 // 8 MB
        private const val MAX_CACHE_KB = 24576 // 24 MB
        private const val MONOCHROME_FALLBACK_DP = 48
        private const val MIN_MONOCHROME_FALLBACK_PX = 72

        private val ICON_PACK_ACTIONS = listOf(
            "org.adw.launcher.THEMES",
            "com.novalauncher.THEME",
            "com.anddoes.launcher.THEME",
            "com.teslacoilsw.launcher.THEME",
            "com.gau.go.launcherex.theme"
        )
    }

    data class IconPackEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?
    )

    private val prefs = PrefsManager.getInstance(context)
    private val packageManager = context.packageManager
    private val iconCache by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L / 10L)
            .toInt()
            .coerceIn(MIN_CACHE_KB, MAX_CACHE_KB)
        object : LruCache<String, Drawable>(maxKb) {
            override fun sizeOf(key: String, value: Drawable): Int {
                return estimateDrawableSizeKb(value)
            }
        }
    }
    private val appFilterCache = mutableMapOf<String, Map<String, String>>()

    fun getIcon(app: AppsProvider.AppEntry): Drawable {
        val source = prefs.getIconSource()
        val selectedPack = if (source == PrefsManager.IconSource.ICON_PACK) {
            prefs.getIconPackPackage()
        } else {
            ""
        }
        val tintColor = if (source == PrefsManager.IconSource.MONOCHROME) {
            resolveSystemMonochromeTintColor()
        } else {
            0
        }
        val cacheKey = buildCacheKey(app, source, selectedPack, tintColor)

        val cached = iconCache.get(cacheKey)
        if (cached != null) {
            return cached.constantState?.newDrawable(context.resources)?.mutate() ?: cached
        }

        val resolved = if (app is AppsProvider.ActivityEntry) {
            when (source) {
                PrefsManager.IconSource.MONOCHROME -> getMonochromeIcon(app, tintColor)
                PrefsManager.IconSource.ICON_PACK -> getIconFromPack(app, selectedPack)
                else -> null
            } ?: appsProvider.getIcon(app)
        } else {
            appsProvider.getIcon(app)
        }

        iconCache.put(cacheKey, resolved)
        return resolved.constantState?.newDrawable(context.resources)?.mutate() ?: resolved
    }

    fun clearCache() {
        iconCache.evictAll()
        appFilterCache.clear()
    }

    @Suppress("DEPRECATION")
    fun trimCache(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                iconCache.evictAll()
                appFilterCache.clear()
            }

            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                iconCache.trimToSize(iconCache.maxSize() / 2)
                if (prefs.getIconSource() != PrefsManager.IconSource.ICON_PACK) {
                    appFilterCache.clear()
                }
            }

            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // Keep decoded icons across normal app switches to avoid heavy re-decode CPU on home return.
                if (prefs.getIconSource() != PrefsManager.IconSource.ICON_PACK) {
                    appFilterCache.clear()
                }
            }
        }
    }

    fun getInstalledIconPacks(): List<IconPackEntry> {
        val foundPackages = linkedSetOf<String>()
        val result = mutableListOf<IconPackEntry>()

        ICON_PACK_ACTIONS.forEach { action ->
            queryIntentActivities(Intent(action)).forEach { resolveInfo ->
                val packageName = resolveInfo.activityInfo?.packageName ?: return@forEach
                if (!foundPackages.add(packageName)) return@forEach
                if (!hasAppFilter(packageName)) return@forEach

                result.add(
                    IconPackEntry(
                        packageName = packageName,
                        label = getIconPackLabel(packageName) ?: packageName,
                        icon = runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
                    )
                )
            }
        }

        return result.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun getIconPackLabel(packageName: String): String? {
        return runCatching {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        }.getOrNull()
    }

    private fun estimateDrawableSizeKb(drawable: Drawable): Int {
        return when {
            drawable is BitmapDrawable -> {
                val bmp = drawable.bitmap ?: return 1
                (bmp.allocationByteCount / 1024).coerceAtLeast(1)
            }

            drawable is ScaledDrawable -> estimateDrawableSizeKb(drawable.wrappedDrawable)

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable -> {
                val fg = drawable.foreground?.let(::estimateDrawableSizeKb) ?: 16
                val bg = drawable.background?.let(::estimateDrawableSizeKb) ?: 16
                (fg + bg).coerceAtLeast(1)
            }

            else -> 1
        }
    }

    private fun getMonochromeIcon(
        app: AppsProvider.AppEntry,
        tintColor: Int
    ): Drawable? {
        val baseIcon = appsProvider.getIcon(app)
        val adaptiveIcon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            baseIcon as? AdaptiveIconDrawable
        } else {
            null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val monochrome = adaptiveIcon?.monochrome
            if (monochrome != null) {
                val tintedDrawable =
                    (monochrome.constantState?.newDrawable()?.mutate() ?: monochrome).apply {
                        setTint(tintColor)
                    }
                return ScaledDrawable(tintedDrawable, MONOCHROME_SCALE)
            }
        }

        return runCatching {
            if (adaptiveIcon != null) {
                val foreground = adaptiveIcon.foreground ?: baseIcon
                val fallback = generateMonochromeFallback(foreground, tintColor)
                ScaledDrawable(fallback, MONOCHROME_SCALE)
            } else {
                generateMonochromeFallback(baseIcon, tintColor)
            }
        }.getOrNull()
    }

    private fun generateMonochromeFallback(source: Drawable, tintColor: Int): Drawable {
        val size = (context.resources.displayMetrics.density * MONOCHROME_FALLBACK_DP)
            .toInt()
            .coerceAtLeast(MIN_MONOCHROME_FALLBACK_PX)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)

            val originalBounds = Rect(source.bounds)
            try {
                source.setBounds(0, 0, size, size)
                source.draw(canvas)
            } finally {
                source.bounds = originalBounds
            }

            val rT = Color.red(tintColor) / 255f
            val gT = Color.green(tintColor) / 255f
            val bT = Color.blue(tintColor) / 255f

            val contrast = 1.35f
            val lr = 0.299f * contrast
            val lg = 0.587f * contrast
            val lb = 0.114f * contrast
            val translate = (1f - contrast) * 0.5f * 255f

            val matrix = floatArrayOf(
                lr * rT, lg * rT, lb * rT, 0f, translate * rT,
                lr * gT, lg * gT, lb * gT, 0f, translate * gT,
                lr * bT, lg * bT, lb * bT, 0f, translate * bT,
                0f, 0f, 0f, 1f, 0f
            )

            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix(matrix))
            }

            val tintedBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val tintedCanvas = Canvas(tintedBitmap)
            tintedCanvas.drawBitmap(bitmap, 0f, 0f, paint)

            return BitmapDrawable(context.resources, tintedBitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun resolveSystemMonochromeTintColor(): Int {
        return ThemeManager.paletteFor(prefs.getTheme(), context).accent_1
    }

    private fun getIconFromPack(
        app: AppsProvider.ActivityEntry,
        packageName: String
    ): Drawable? {
        if (packageName.isBlank()) return null

        val drawableName = resolvePackDrawableName(packageName, app.activityInfo.componentName)
            ?: return null

        return runCatching {
            val resources = packageManager.getResourcesForApplication(packageName)

            var drawableId = resources.getIdentifier(drawableName, "drawable", packageName)
            if (drawableId == 0) {
                drawableId = resources.getIdentifier(drawableName, "mipmap", packageName)
            }
            if (drawableId == 0) return null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                resources.getDrawable(drawableId, null)
            } else {
                @Suppress("DEPRECATION")
                resources.getDrawable(drawableId)
            }
        }.getOrNull()
    }

    private fun resolvePackDrawableName(
        packageName: String,
        componentName: ComponentName
    ): String? {
        if (appFilterCache.isNotEmpty() && !appFilterCache.containsKey(packageName)) {
            appFilterCache.clear()
        }
        val appFilterMap = appFilterCache.getOrPut(packageName) { loadAppFilter(packageName) }
        if (appFilterMap.isEmpty()) return null

        buildComponentLookupKeys(componentName).forEach { key ->
            appFilterMap[key]?.let { drawableName ->
                return drawableName
            }
        }

        return null
    }

    private fun buildComponentLookupKeys(componentName: ComponentName): List<String> {
        val packageName = componentName.packageName
        val fullClassName = componentName.className
        val shortClassName = if (fullClassName.startsWith("$packageName.")) {
            fullClassName.removePrefix(packageName)
        } else {
            fullClassName
        }

        val candidates = listOf(
            "ComponentInfo{$packageName/$fullClassName}",
            "ComponentInfo{$packageName/$shortClassName}",
            "$packageName/$fullClassName",
            "$packageName/$shortClassName"
        )

        return candidates.mapNotNull { normalizeComponent(it) }.distinct()
    }

    private fun hasAppFilter(packageName: String): Boolean {
        appFilterCache[packageName]?.let { return it.isNotEmpty() }
        return hasAppFilterInXmlResources(packageName) || hasAppFilterInAssets(packageName)
    }

    private fun hasAppFilterInXmlResources(packageName: String): Boolean {
        return runCatching {
            val resources = packageManager.getResourcesForApplication(packageName)
            val appFilterId = resources.getIdentifier("appfilter", "xml", packageName)
            if (appFilterId == 0) return false

            val parser = resources.getXml(appFilterId)
            try {
                parserHasValidItem(parser)
            } finally {
                parser.close()
            }
        }.getOrDefault(false)
    }

    private fun hasAppFilterInAssets(packageName: String): Boolean {
        return runCatching {
            val packageContext =
                context.createPackageContext(packageName, Context.CONTEXT_IGNORE_SECURITY)
            packageContext.assets.open("appfilter.xml").use { stream ->
                val parser = Xml.newPullParser()
                parser.setInput(stream, "utf-8")
                parserHasValidItem(parser)
            }
        }.getOrDefault(false)
    }

    private fun parserHasValidItem(parser: XmlPullParser): Boolean {
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG &&
                parser.name.equals("item", ignoreCase = true)
            ) {
                val component = parser.getAttributeValue(null, "component")
                val drawable = parser.getAttributeValue(null, "drawable")
                if (normalizeComponent(component) != null && !drawable.isNullOrBlank()) {
                    return true
                }
            }
            eventType = parser.next()
        }
        return false
    }

    private fun loadAppFilter(packageName: String): Map<String, String> {
        val fromXmlResources = loadAppFilterFromXmlResources(packageName)
        if (fromXmlResources.isNotEmpty()) {
            return fromXmlResources
        }

        return loadAppFilterFromAssets(packageName)
    }

    private fun loadAppFilterFromXmlResources(packageName: String): Map<String, String> {
        return runCatching {
            val resources = packageManager.getResourcesForApplication(packageName)
            val appFilterId = resources.getIdentifier("appfilter", "xml", packageName)
            if (appFilterId == 0) return emptyMap()

            val parser = resources.getXml(appFilterId)
            try {
                parseAppFilter(parser)
            } finally {
                parser.close()
            }
        }.getOrElse { emptyMap() }
    }

    private fun loadAppFilterFromAssets(packageName: String): Map<String, String> {
        return runCatching {
            val packageContext =
                context.createPackageContext(packageName, Context.CONTEXT_IGNORE_SECURITY)
            packageContext.assets.open("appfilter.xml").use { stream ->
                val parser = Xml.newPullParser()
                parser.setInput(stream, "utf-8")
                parseAppFilter(parser)
            }
        }.getOrElse { emptyMap() }
    }

    private fun parseAppFilter(parser: XmlPullParser): Map<String, String> {
        val appFilterMap = mutableMapOf<String, String>()
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG && parser.name.equals(
                    "item",
                    ignoreCase = true
                )
            ) {
                val component = parser.getAttributeValue(null, "component")
                val drawable = parser.getAttributeValue(null, "drawable")

                val normalizedComponent = normalizeComponent(component)
                if (normalizedComponent != null && !drawable.isNullOrBlank()) {
                    appFilterMap[normalizedComponent] = drawable.trim()
                }
            }

            eventType = parser.next()
        }

        return appFilterMap
    }

    private fun normalizeComponent(component: String?): String? {
        if (component.isNullOrBlank()) return null

        var normalized = component.trim()
        if (normalized.startsWith("ComponentInfo{") && normalized.endsWith("}")) {
            normalized = normalized.removePrefix("ComponentInfo{").removeSuffix("}")
        }

        val slashIndex = normalized.indexOf('/')
        if (slashIndex <= 0 || slashIndex == normalized.lastIndex) return null

        val packageName = normalized.substring(0, slashIndex).trim()
        var className = normalized.substring(slashIndex + 1).trim()
        if (packageName.isEmpty() || className.isEmpty()) return null

        className = when {
            className.startsWith(".") -> packageName + className
            className.startsWith(packageName) -> className
            else -> "$packageName.$className"
        }

        return "${packageName.lowercase(Locale.ROOT)}/${className.lowercase(Locale.ROOT)}"
    }

    private fun queryIntentActivities(intent: Intent): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, 0)
        }
    }

    private fun buildCacheKey(
        app: AppsProvider.AppEntry,
        source: String,
        selectedPack: String,
        tintColor: Int
    ): String {
        return when (app) {
            is AppsProvider.ActivityEntry ->
                "$source:$selectedPack:$tintColor:${app.packageName}:${app.activityInfo.componentName.className}:${app.userHandle.hashCode()}"

            is AppsProvider.DisabledEntry ->
                "disabled:${app.packageName}:${app.componentName.className}:${app.userHandle.hashCode()}"

            is AppsProvider.ShortcutEntry ->
                "shortcut:${app.packageName}:${app.shortcutId}:${app.userHandle.hashCode()}"
        }
    }

    private class ScaledDrawable(
        val wrappedDrawable: Drawable,
        private val scale: Float
    ) : Drawable() {

        override fun draw(canvas: Canvas) {
            val bounds = bounds
            val saveCount = canvas.save()
            canvas.scale(scale, scale, bounds.exactCenterX(), bounds.exactCenterY())
            wrappedDrawable.bounds = bounds
            wrappedDrawable.draw(canvas)
            canvas.restoreToCount(saveCount)
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            wrappedDrawable.bounds = bounds
        }

        override fun setAlpha(alpha: Int) {
            wrappedDrawable.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            wrappedDrawable.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = wrappedDrawable.intrinsicWidth

        override fun getIntrinsicHeight(): Int = wrappedDrawable.intrinsicHeight

        override fun mutate(): Drawable {
            wrappedDrawable.mutate()
            return this
        }

        override fun getConstantState(): ConstantState? {
            val state = wrappedDrawable.constantState ?: return null
            return ScaledConstantState(state, scale)
        }

        private class ScaledConstantState(
            private val wrappedState: ConstantState,
            private val scale: Float
        ) : ConstantState() {
            override fun newDrawable(): Drawable {
                return ScaledDrawable(wrappedState.newDrawable(), scale)
            }

            override fun newDrawable(res: android.content.res.Resources?): Drawable {
                return ScaledDrawable(wrappedState.newDrawable(res), scale)
            }

            override fun getChangingConfigurations(): Int = wrappedState.changingConfigurations
        }
    }
}
