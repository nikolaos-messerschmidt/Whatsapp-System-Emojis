package com.nikomesserschmidt.wasysmoji

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Redirects WhatsApp emoji rendering to Android's system emoji font.
 *
 * Update-sicher: Es gibt keine hardcodierten obfuskierten Namen mehr.
 *  - Anker (DexKit):  Single-Emoji-View = Klasse mit den unobfuskierten Methoden
 *                     setImageView(BitmapDrawable) + getAnimatedEmojiFileProvider()
 *  - Per Reflection:  EmojiManager     = Feldtyp der View mit mehreren BitmapDrawable-Methoden
 *                     Animated Provider = Rückgabetyp von getAnimatedEmojiFileProvider()
 *                     ImageView-Feld   = erstes Feld vom Typ ImageView
 *  - Per DexKit:      Inline-Span-Klassen = Aufrufer des EmojiManagers, die ImageSpan.<init> aufrufen
 */
class Hook : IXposedHookLoadPackage {

    private companion object {
        const val WA_PACKAGE = "com.whatsapp"
        const val TAG = "BlobmojiWA: "
        const val BITMAP_DRAWABLE = "android.graphics.drawable.BitmapDrawable"
        const val RESOURCES = "android.content.res.Resources"
        const val IMAGE_SPAN = "android.text.style.ImageSpan"

        fun log(msg: String) = XposedBridge.log(TAG + msg)
    }

    private class Anchors(val view: String, val spans: Set<String>)

    @Volatile private var viewName = ""
    @Volatile private var managerName = ""
    @Volatile private var spanNames: Set<String> = emptySet()
    private val seenCallers = ConcurrentHashMap.newKeySet<String>()
    private val cpCache = HashMap<Class<*>, Method?>()

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName != WA_PACKAGE) return
        try {
            val anchors = resolveAnchors(lp)
            viewName = anchors.view
            spanNames = anchors.spans
            val viewClass = lp.classLoader.loadClass(anchors.view)
            if (anchors.spans.isEmpty()) log("WARNUNG: keine Inline-Span-Klasse gefunden, Chat-Text bleibt evtl. geclippt")

            runCatching { hookManager(viewClass) }.onFailure { log("manager hook failed: $it") }
            runCatching { hookView(viewClass) }.onFailure { log("view hook failed: $it") }
            runCatching { hookProvider(viewClass) }.onFailure { log("provider hook failed: $it") }
            log("hooks installed (view=${anchors.view}, spans=${anchors.spans})")
        } catch (t: Throwable) {
            log("failed: ${t.message}")
            XposedBridge.log(t)
        }
    }

    // ---------------------------------------------------------------- Anker finden

    private fun resolveAnchors(lp: XC_LoadPackage.LoadPackageParam): Anchors {
        val apk = File(lp.appInfo.sourceDir)
        val key = "${apk.length()}-${apk.lastModified()}"
        val cache = File(lp.appInfo.dataDir, "wasysmoji.cache")

        runCatching {
            if (cache.exists()) {
                val p = Properties().apply { cache.inputStream().use { load(it) } }
                if (p.getProperty("key") == key) {
                    val spans = p.getProperty("spans").split(",").filter { it.isNotEmpty() }.toSet()
                    log("anchors from cache")
                    return Anchors(p.getProperty("view"), spans)
                }
            }
        }

        log("scanning dex (cache miss) ...")
        val t0 = System.currentTimeMillis()
        System.loadLibrary("dexkit")
        val anchors = DexKitBridge.create(lp.appInfo.sourceDir).use { bridge ->
            val viewData = bridge.findClass {
                matcher {
                    methods {
                        add {
                            name("setImageView")
                            paramTypes(BITMAP_DRAWABLE)
                        }
                        add { name("getAnimatedEmojiFileProvider") }
                    }
                }
            }.singleOrNull() ?: error("view anchor broke (setImageView + getAnimatedEmojiFileProvider)")

            val viewClass = lp.classLoader.loadClass(viewData.name)
            val manager = findManagerClass(viewClass) ?: error("manager anchor broke (no field with BitmapDrawable methods)")
            val managerData = bridge.getClassData(manager.name) ?: error("manager not in dex: ${manager.name}")

            val spans = managerData.methods
                .filter {
                    it.returnTypeName == BITMAP_DRAWABLE &&
                        it.paramTypeNames.size == 3 &&
                        it.paramTypeNames.first() == RESOURCES
                }
                .flatMap { it.callers }
                .filter { caller -> caller.invokes.any { it.className == IMAGE_SPAN && it.isConstructor } }
                .map { it.className }
                .toSet()

            Anchors(viewData.name, spans)
        }
        log("scan done in ${System.currentTimeMillis() - t0} ms: view=${anchors.view} spans=${anchors.spans}")

        if (anchors.spans.isNotEmpty()) {
            runCatching {
                val p = Properties().apply {
                    setProperty("key", key)
                    setProperty("view", anchors.view)
                    setProperty("spans", anchors.spans.joinToString(","))
                }
                cache.outputStream().use { p.store(it, null) }
            }
        }
        return anchors
    }

    private fun isManager(c: Class<*>): Boolean = c.methods.count {
        !Modifier.isStatic(it.modifiers) &&
            it.returnType == BitmapDrawable::class.java &&
            it.parameterTypes.firstOrNull() == Resources::class.java
    } >= 2

    private fun findManagerClass(view: Class<*>): Class<*>? {
        var c: Class<*>? = view
        while (c != null && !c.name.startsWith("android.")) {
            c.declaredFields.firstOrNull { isManager(it.type) }?.let { return it.type }
            c = c.superclass
        }
        return null
    }

    // ---------------------------------------------------------------- Hooks

    private fun hookManager(viewClass: Class<*>) {
        val manager = findManagerClass(viewClass) ?: error("manager not found")
        managerName = manager.name
        var count = 0
        for (m in manager.declaredMethods) {
            if (!Modifier.isPublic(m.modifiers) || Modifier.isStatic(m.modifiers)) continue
            if (m.returnType != BitmapDrawable::class.java) continue
            if (m.parameterTypes.firstOrNull() != Resources::class.java) continue
            val isSpanMethod = m.parameterTypes.size == 3
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val stack = Thread.currentThread().stackTrace
                    learn(m.name, stack)
                    // Inline-Chattext: Unicode stehen lassen, Android rendert es selbst
                    if (isSpanMethod && stack.any { it.className in spanNames }) {
                        param.result = null
                        return
                    }
                    val res = param.args[0] as? Resources ?: return
                    val cps = findCodePoints(param.args) ?: return
                    val standalone = stack.any { it.className == viewName }
                    makeSystemEmojiDrawable(res, cps, standalone)?.let { param.result = it }
                }
            })
            log("replaced ${m.name}(${m.parameterTypes.size} params)")
            count++
        }
        if (count == 0) error("0 manager methods replaced in ${manager.name}")
        log("replaced $count emoji bitmap methods in ${manager.name}")
    }

    private fun hookView(viewClass: Class<*>) {
        val imageField = generateSequence<Class<*>>(viewClass) { it.superclass }
            .takeWhile { !it.name.startsWith("android.") }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { ImageView::class.java.isAssignableFrom(it.type) }
            ?.apply { isAccessible = true }
            ?: error("no ImageView field in ${viewClass.name}")

        var count = 0
        for (m in viewClass.declaredMethods) {
            if (m.name != "setImageView") continue
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val image = imageField.get(param.thisObject) as? ImageView ?: return
                    image.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    image.adjustViewBounds = false
                    image.drawable?.apply {
                        setBounds(0, 0, image.width, image.height)
                        invalidateSelf()
                    }
                }
            })
            count++
        }
        if (count == 0) error("0 setImageView hooks in ${viewClass.name}")
        log("hooked $count setImageView in ${viewClass.name}")
    }

    /** Animierte Emoji-Assets abschalten, damit der statische System-Glyph genutzt wird. */
    private fun hookProvider(viewClass: Class<*>) {
        val provider = viewClass.declaredMethods
            .firstOrNull { it.name == "getAnimatedEmojiFileProvider" }?.returnType
            ?: error("getAnimatedEmojiFileProvider not found")
        var count = 0
        for (m in provider.declaredMethods) {
            if (Modifier.isStatic(m.modifiers)) continue
            if (m.parameterTypes.size != 1 || m.parameterTypes[0] != String::class.java) continue
            if (m.returnType.isPrimitive) continue
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = null
                }
            })
            log("disabled animated ${provider.name}.${m.name}")
            count++
        }
        if (count == 0) error("0 provider methods in ${provider.name}")
    }

    // ---------------------------------------------------------------- Learn-Log

    /** Loggt, welche Klassen den Manager aufrufen (einmal pro Kombination). */
    private fun learn(method: String, stack: Array<StackTraceElement>) {
        if (seenCallers.size >= 40) return
        val caller = stack.firstOrNull {
            val n = it.className
            n != managerName && !n.startsWith("java.") && !n.startsWith("dalvik.") &&
                !n.startsWith("de.robv") && !n.startsWith("LSPHooker") && !n.startsWith("org.lsposed") && !n.startsWith("com.nikomesserschmidt")
        } ?: return
        if (seenCallers.add("$method<-${caller.className}")) {
            log("caller $method <- ${caller.className}.${caller.methodName}")
        }
    }

    // ---------------------------------------------------------------- Codepoints + Zeichnen

    /** Das Emoji-Objekt hat eine parameterlose Methode, die int[] (Codepoints) liefert. */
    private fun cpMethod(c: Class<*>): Method? = synchronized(cpCache) {
        if (cpCache.containsKey(c)) {
            cpCache[c]
        } else {
            val m = (c.methods + c.declaredMethods).firstOrNull {
                it.parameterTypes.isEmpty() && !Modifier.isStatic(it.modifiers) &&
                    it.returnType == IntArray::class.java
            }?.also { it.isAccessible = true }
            if (m != null) log("codepoints via ${c.name}.${m.name}()")
            cpCache[c] = m
            m
        }
    }

    private fun findCodePoints(args: Array<Any?>): IntArray? {
        for (arg in args) {
            if (arg == null || arg is Resources || arg is Number || arg is Boolean) continue
            val m = cpMethod(arg.javaClass) ?: continue
            val value = runCatching { m.invoke(arg) as? IntArray }.getOrNull() ?: continue
            val clean = value.filter { it !in 0xD800..0xDFFF }.toIntArray()
            if (clean.isNotEmpty()) return clean
        }
        return null
    }

    private fun makeSystemEmojiDrawable(
        resources: Resources,
        codePoints: IntArray,
        standalone: Boolean
    ): BitmapDrawable? {
        val text = buildString {
            for (cp in codePoints) {
                if (Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) appendCodePoint(cp)
            }
        }
        if (text.isEmpty()) return null

        val size = if (standalone) 512 else 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
            textSize = size * 0.98f
        }
        val maxWidth = size * 0.96f
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) paint.textSize *= maxWidth / measured
        val fm = paint.fontMetrics
        Canvas(bitmap).drawText(text, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, paint)

        // transparente Ränder abschneiden
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        var left = size
        var top = size
        var right = -1
        var bottom = -1
        for (y in 0 until size) {
            for (x in 0 until size) {
                if ((pixels[y * size + x] ushr 24) != 0) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        if (right < left || bottom < top) return null
        val margin = if (standalone) 4 else 2
        left = (left - margin).coerceAtLeast(0)
        top = (top - margin).coerceAtLeast(0)
        right = (right + margin).coerceAtMost(size - 1)
        bottom = (bottom + margin).coerceAtMost(size - 1)
        val cropped = Bitmap.createBitmap(bitmap, left, top, right - left + 1, bottom - top + 1)
        if (cropped !== bitmap) bitmap.recycle()

        // WhatsApp erwartet quadratische Bounds
        val side = maxOf(cropped.width, cropped.height)
        val square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        Canvas(square).drawBitmap(
            cropped,
            (side - cropped.width) / 2f,
            (side - cropped.height) / 2f,
            null
        )
        cropped.recycle()
        return BitmapDrawable(resources, square)
    }
}
