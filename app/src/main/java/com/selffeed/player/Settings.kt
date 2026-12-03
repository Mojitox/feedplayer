package com.selffeed.player

import android.content.Context

/** 全局开关的持久化 */
object Settings {

    private const val PREF_NAME = "feed_player_settings"
    private const val KEY_AUTO_NEXT = "auto_next"
    private const val KEY_LOCK_ROTATION = "lock_rotation"
    private const val KEY_PIP = "pip"
    private const val KEY_FRAME = "frame_mode"
    private const val KEY_SHARPEN = "sharpen"
    private const val KEY_SPEED = "default_speed"
    private const val KEY_SCOPE = "folder_scope"
    private const val KEY_SCOPES = "folder_scopes"
    private const val KEY_SHUFFLE = "shuffle"
    private const val KEY_IMAGE_INTERVAL = "image_interval"

    const val FRAME_AUTO = 0
    const val FRAME_FILL = 1
    const val FRAME_FIT = 2

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    var autoNext: Boolean = false
        private set

    var rotationLocked: Boolean = false
        private set

    /** 画中画，默认关闭，要自己打开才会在切出去时缩成小窗 */
    var pip: Boolean = false
        private set

    /** 画面填充方式：一直完整（默认）/ 一直铺满 / 自动（单格完整、多格铺满） */
    var frameMode: Int = FRAME_FIT
        private set

    /** GL 锐化，默认关；只有单列会真正生效 */
    var sharpen: Boolean = false
        private set

    /** 新打开一个视频时的默认倍速 */
    var defaultSpeed: Float = 1f
        private set

    /** 上次选定的扫描范围（老版本只有一个，留着做迁移用） */
    var folderScope: String? = null
        private set

    /** 现在扫的是哪些文件夹，可以有多个；每项是一个 tree uri 字符串 */
    var folderScopes: List<String> = emptyList()
        private set

    /** 自动连播时的顺序：false = 顺序，true = 随机 */
    var shuffle: Boolean = false
        private set

    fun load(context: Context) {
        autoNext = prefs(context).getBoolean(KEY_AUTO_NEXT, false)
        rotationLocked = prefs(context).getBoolean(KEY_LOCK_ROTATION, false)
        pip = prefs(context).getBoolean(KEY_PIP, false)
        frameMode = prefs(context).getInt(KEY_FRAME, FRAME_FIT)
        sharpen = prefs(context).getBoolean(KEY_SHARPEN, false)
        val speed = prefs(context).getFloat(KEY_SPEED, 1f)
        defaultSpeed = if (speed <= 0f) 1f else speed
        folderScope = prefs(context).getString(KEY_SCOPE, null)
        folderScopes = prefs(context).getString(KEY_SCOPES, null)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        shuffle = prefs(context).getBoolean(KEY_SHUFFLE, false)
        imageIntervalMs = prefs(context).getLong(KEY_IMAGE_INTERVAL, 4000L)
    }

    fun setAutoNext(context: Context, value: Boolean) {
        autoNext = value
        prefs(context).edit().putBoolean(KEY_AUTO_NEXT, value).apply()
    }

    fun setRotationLocked(context: Context, value: Boolean) {
        rotationLocked = value
        prefs(context).edit().putBoolean(KEY_LOCK_ROTATION, value).apply()
    }

    fun setPip(context: Context, value: Boolean) {
        pip = value
        prefs(context).edit().putBoolean(KEY_PIP, value).apply()
    }

    fun setFrameMode(context: Context, value: Int) {
        frameMode = value
        prefs(context).edit().putInt(KEY_FRAME, value).apply()
    }

    fun setSharpen(context: Context, value: Boolean) {
        sharpen = value
        prefs(context).edit().putBoolean(KEY_SHARPEN, value).apply()
    }

    fun setDefaultSpeed(context: Context, value: Float) {
        defaultSpeed = if (value <= 0f) 1f else value
        prefs(context).edit().putFloat(KEY_SPEED, defaultSpeed).apply()
    }

    /** 多目录：一次存一整份清单，顺手把第一个写回老键，老逻辑看到的还是「主目录」 */
    fun setFolderScopes(context: Context, values: List<String>) {
        folderScopes = values
        folderScope = values.firstOrNull()
        prefs(context).edit()
            .putString(KEY_SCOPES, values.joinToString("\n"))
            .putString(KEY_SCOPE, folderScope)
            .apply()
    }

    fun setShuffle(context: Context, value: Boolean) {
        shuffle = value
        prefs(context).edit().putBoolean(KEY_SHUFFLE, value).apply()
    }

    // ---------- 双列时每一列自己的播法 ----------

    private fun splitKey(cell: Int) = "split_mode_$cell"

    /**
     * 0 单循环 / 1 顺序 / 2 随机，每一格各记各的。
     * 默认「顺序」：这样双列、四宫格里每一格都会顺着自己那一列往下走，
     * 池子里的内容一定轮得到；想要某一格钉住不动，自己点成「单循」。
     */
    fun splitMode(context: Context, cell: Int): Int =
        prefs(context).getInt(splitKey(cell), PlayerPool.MODE_ORDER)

    fun setSplitMode(context: Context, cell: Int, mode: Int) {
        prefs(context).edit().putInt(splitKey(cell), mode).apply()
    }

    // ---------- 图片 ----------

    /** 新加一组图片时，每张默认停多久 */
    var imageIntervalMs: Long = 4000L
        private set

    fun setImageInterval(context: Context, value: Long) {
        imageIntervalMs = value.coerceAtLeast(1000L)
        prefs(context).edit().putLong(KEY_IMAGE_INTERVAL, imageIntervalMs).apply()
    }
}

