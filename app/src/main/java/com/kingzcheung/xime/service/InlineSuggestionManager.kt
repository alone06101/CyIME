package com.kingzcheung.xime.service

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.SurfaceControl
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlineContentView
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kingzcheung.xime.R
import java.util.concurrent.Executor
import com.kingzcheung.xime.platform.AndroidPlatform

/**
 * 进程内共享的 InlineSuggestion 视图缓存。
 *
 * [InlineSuggestion.inflate] 对同一个对象实例只能调用一次，重复调用会抛出
 * `IllegalStateException("Already called #inflate()")`。这里按对象缓存已
 * inflate 的 [InlineContentView]，跨重组/进出组合复用，并在建议更新或清除时
 * 释放旧视图对应的 surface。
 */
internal object InlineSuggestionViews {
    val views = mutableStateMapOf<InlineSuggestion, InlineContentView?>()

    /**
     * 只用来显示的保留缓存：inflate 回调到达时目标建议可能已被 clear()/retain() 移出 [views]
     * （16:08 日志：size=1 → tick=1 重组 → view 仍 false，就是回调被 containsKey 挡住）。
     * 这里无条件收下视图，Compose 侧 views 取不到时再从 retained 取。
     */
    val retained = mutableStateMapOf<InlineSuggestion, InlineContentView?>()

    /**
     * 曾经 inflate 过的对象。系统可能把同一个 InlineSuggestion 实例在建议刷新后再交回来，
     * 而此时 [views] 已被 release 清掉；再 inflate 一次就会抛 Already called #inflate()。
     * 这里用弱引用集合记一辈子，宁可这一条建议不显示，也不能让输入法崩。
     */
    private val inflated: MutableSet<InlineSuggestion> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<InlineSuggestion, Boolean>())

    /**
     * 候选栏现在的样子，由键盘报上来（[CandidateBar] 每次重组时更新）；下次向系统要建议时按它画胶囊。
     * 字色、强调色用键盘真正在用的颜色（背景图、玻璃下的字色和主题表里的不一定一样）；
     * [chipMaxWidthPx] 是「<」和收起键之间那块的宽度：一条建议最宽到这里，不会伸出去压住收起键（12-02）。
     * 0 表示还没报过，用主题表的颜色和按屏宽估的宽度。
     */
    @Volatile var textColorArgb: Int = 0
    @Volatile var accentColorArgb: Int = 0
    @Volatile var chipMaxWidthPx: Int = 0

    private val inflateExecutor: Executor =
        Executor { command -> Handler(Looper.getMainLooper()).post(command) }

    @RequiresApi(Build.VERSION_CODES.R)
    fun inflate(suggestion: InlineSuggestion, context: Context, size: Size, onReady: (() -> Unit)? = null) {
        // inflate 只能对同一个对象调用一次：并发调用或系统复用同一实例时直接跳过
        synchronized(views) {
            if (views.containsKey(suggestion) || !inflated.add(suggestion)) {
                android.util.Log.i("InlineSuggestionView", "skip inflate key=${System.identityHashCode(suggestion)}")
                onReady?.invoke()
                return
            }
            // null 表示已向系统请求。撤下建议时会移除此项，迟到的回调不能把它加回来。
            views[suggestion] = null
        }
        android.util.Log.i("InlineSuggestionView", "inflate req ${size.width}x${size.height} key=${System.identityHashCode(suggestion)}")
        try {
            suggestion.inflate(context, size, inflateExecutor) { contentView ->
                android.util.Log.i("InlineSuggestionView", "inflated view=${contentView != null} key=${System.identityHashCode(suggestion)}")
                // 无条件收下：目标可能已被 clear()/retain() 移出 views
                retained[suggestion] = contentView
                if (views.containsKey(suggestion)) views[suggestion] = contentView
                // SnapshotStateMap 的写入不一定会让这里立刻重组，交给调用方自己刷新一次
                onReady?.invoke()
            }
        } catch (e: IllegalStateException) {
            android.util.Log.w("InlineSuggestionView", "inflate already called key=${System.identityHashCode(suggestion)}", e)
            synchronized(views) { views.remove(suggestion) }
        } catch (t: Throwable) {
            android.util.Log.e("InlineSuggestionView", "inflate failed key=${System.identityHashCode(suggestion)}", t)
            synchronized(views) { views.remove(suggestion) }
        }
    }

    /** 最多留住多少条已 inflate 的视图；超过才真正释放最旧的，避免 surface 无限增长。 */
    private const val MAX_RETAINED = 16

    @RequiresApi(Build.VERSION_CODES.R)
    fun retain(keep: Collection<InlineSuggestion>) {
        val keepSet = keep.toSet()
        val stale = views.keys.filter { it !in keepSet }
        // 不要在这里改 visibility：AndroidView 的 update 只在重组时按 shown 调 showSurface，
        // 这里设成 INVISIBLE 之后若不再重组，建议就一直隐形（12-09：日志 size=1 但屏幕上看不到）。
        if (views.size <= MAX_RETAINED) return
        stale.take(views.size - MAX_RETAINED).forEach { release(it) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun releaseAll() {
        views.keys.toList().forEach { release(it) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun release(suggestion: InlineSuggestion) {
        val view = views.remove(suggestion) ?: retained.remove(suggestion) ?: return
        retained.remove(suggestion)
        view.surfaceControl?.let { sc ->
            runCatching { SurfaceControl.Transaction().reparent(sc, null).apply() }
        }
    }
}

class InlineSuggestionManager(private val context: Context) {

    var suggestions by mutableStateOf<List<InlineSuggestion>>(emptyList())
        private set

    var isAvailable: Boolean = false
        private set

    var candidateTextColorArgb: Int = Color.BLACK
    var isDarkTheme: Boolean = false

    @RequiresApi(Build.VERSION_CODES.R)
    fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        Log.i("InlineSuggestionManager", "onCreateInlineSuggestionsRequest called")
        return try {
            val textColor = InlineSuggestionViews.textColorArgb.takeIf { it != 0 } ?: candidateTextColorArgb
            val altTextColor = (textColor and 0x00FFFFFF) or (0x99 shl 24)
            // 和剪贴板胶囊同一个样子（他 12-02「剪贴板怎么做 密码就怎么做」）：两头圆、强调色细边、淡淡的强调色底。
            // 只能整张染一个色，所以描边和底的深浅写在图里（见 bg_inline_suggestion_*）。
            val accent = InlineSuggestionViews.accentColorArgb.takeIf { it != 0 } ?: textColor
            val chipDrawable = if (isDarkTheme) {
                R.drawable.bg_inline_suggestion_dark
            } else {
                R.drawable.bg_inline_suggestion_light
            }
            val chipBg = Icon.createWithResource(context, chipDrawable).apply {
                setTint(accent)
            }
            val density = context.resources.displayMetrics.density
            val style = InlineSuggestionUi.newStyleBuilder()
                .setSingleIconChipStyle(
                    ViewStyle.Builder()
                        .setBackgroundColor(Color.TRANSPARENT)
                        .setPadding(0, 0, 0, 0)
                        .build()
                )
                .setChipStyle(
                    ViewStyle.Builder()
                        .setBackground(chipBg)
                        .setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                        .build()
                )
                .setTitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(textColor)
                        .setTextSize(15f)
                        .build()
                )
                .setSubtitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(altTextColor)
                        .setTextSize(12f)
                        .build()
                )
                .build()
            val styleBundle = UiVersions.newStylesBuilder()
                .addStyle(style)
                .build()
            // 按内容排宽，长账号、长邮箱也尽量整条显示（GitHub #117）；但最宽只到「<」和收起键之间那块，
            // 原来最宽到屏幕宽，长的一条伸出去盖住右边的收起键，字和按钮叠在一起（12-02 他的截图）。
            val screenWidth = context.resources.displayMetrics.widthPixels
            val maxChipWidth = InlineSuggestionViews.chipMaxWidthPx.takeIf { it > 0 }
                ?: (screenWidth - (2 * 64 + 24) * density).toInt()
            val spec = InlinePresentationSpec.Builder(
                // 下限不能是 0：系统会认为这块区域没有可用尺寸，直接不给建议
                Size((120 * density).toInt(), (40 * density).toInt()),
                Size(maxChipWidth.coerceIn((120 * density).toInt(), screenWidth), 400)
            ).setStyle(styleBundle).build()
            InlineSuggestionsRequest.Builder(listOf(spec))
                .setMaxSuggestionCount(InlineSuggestionsRequest.SUGGESTION_COUNT_UNLIMITED)
                .build()
                .also { Log.i("InlineSuggestionManager", "request built maxChipWidth=$maxChipWidth") }
        } catch (e: Throwable) {
            Log.w("InlineSuggestionManager", "onCreateInlineSuggestionsRequest failed", e)
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        Log.i("InlineSuggestionManager", "onInlineSuggestionsResponse size=${response.inlineSuggestions.size}")
        isAvailable = true
        val newSuggestions = response.inlineSuggestions
        // 空响应表示宿主撤销了建议（如用户开始输入），需清除旧建议
        if (newSuggestions.isEmpty() && suggestions.isEmpty()) {
            return true
        }
        suggestions = newSuggestions
        InlineSuggestionViews.retain(newSuggestions)
        return true
    }

    fun clear() {
        suggestions = emptyList()
        isAvailable = false
        if (AndroidPlatform.inlineSuggestions) {
            InlineSuggestionViews.releaseAll()
        }
    }
}
