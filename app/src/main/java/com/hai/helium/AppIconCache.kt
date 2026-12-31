package com.hai.helium

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 应用图标内存缓存；读取和解码都在 IO 线程。 */
internal object AppIconCache {
    private val cache = GenerationCache<ImageBitmap>(256)

    /** 每次失效递增，界面据此重新加载。 */
    var generation by mutableIntStateOf(0)
        private set

    fun sizePx(): Int = if (Build.VERSION.SDK_INT >= 31) 144 else 112

    fun get(packageName: String, sizePx: Int): ImageBitmap? = cache.get("$packageName@$sizePx")

    suspend fun load(context: Context, packageName: String, preloaded: Drawable?, sizePx: Int): ImageBitmap? {
        get(packageName, sizePx)?.let { return it }
        return withContext(Dispatchers.IO) {
            var bitmap: ImageBitmap? = null
            // 解码期间发生失效就丢弃旧结果重读。
            for (attempt in 0 until 3) {
                val startedAt = cache.epoch()
                bitmap = runCatching {
                    val drawable = preloaded?.constantState?.newDrawable()
                        ?: context.packageManager.getApplicationIcon(packageName)
                    drawable.mutate().toBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).asImageBitmap()
                }.getOrNull()
                val decoded = bitmap ?: break
                if (cache.putIfCurrent("$packageName@$sizePx", decoded, startedAt)) break
            }
            bitmap
        }
    }

    suspend fun prefetch(context: Context, packageNames: Collection<String>, sizePx: Int) {
        packageNames.forEach { load(context, it, null, sizePx) }
    }

    fun invalidate(packageName: String) {
        cache.remove("$packageName@${sizePx()}")
        generation++
    }

    fun invalidateAll() {
        cache.clear()
        generation++
    }
}
