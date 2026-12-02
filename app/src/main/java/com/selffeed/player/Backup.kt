package com.selffeed.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置备份：一个小 JSON（随机池内容 + 收藏 + 设置）。
 *
 * 这个 App 每次装新版都得先卸载（CI 每次临时签名），一卸载 SharedPreferences 就没了，
 * 所以池子和设置必须能自己存档、装回来再读进去。只存 uri 清单，文件本身不动。
 */
object Backup {

    private const val POOL_PREF = "feed_player_pool"
    private const val POOL_KEY = "uris"
    private const val FAV_PREF = "feed_player_favorites"
    private const val FAV_KEY = "uris"

    /** 文件里只留这份 JSON，认一下牌子，别把别的 JSON 读进来 */
    private const val APP_TAG = "FeedPlayer"
    private const val VERSION = 1

    private fun splitUris(raw: String?): List<String> =
        raw.orEmpty().split('\n').map { it.trim() }.filter { it.isNotBlank() }

    fun pool(context: Context): List<String> = splitUris(
        context.getSharedPreferences(POOL_PREF, Context.MODE_PRIVATE)
            .getString(POOL_KEY, "")
    )

    fun favorites(context: Context): List<String> = splitUris(
        context.getSharedPreferences(FAV_PREF, Context.MODE_PRIVATE)
            .getString(FAV_KEY, "")
    )

    private fun JSONArray.toStringList(): List<String> {
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val one = optString(i, "")
            if (one.isNotBlank()) out.add(one)
        }
        return out
    }

    /** 当前配置写成 JSON 文本 */
    fun build(context: Context): String {
        val json = JSONObject()
        json.put("app", APP_TAG)
        json.put("version", VERSION)
        json.put("exportedAt", System.currentTimeMillis())
        json.put("pool", JSONArray(pool(context)))
        json.put("favorites", JSONArray(favorites(context)))

        val settings = JSONObject()
        settings.put("autoNext", Settings.autoNext)
        settings.put("rotationLocked", Settings.rotationLocked)
        settings.put("pip", Settings.pip)
        settings.put("frameMode", Settings.frameMode)
        settings.put("sharpen", Settings.sharpen)
        settings.put("defaultSpeed", Settings.defaultSpeed.toDouble())
        settings.put("shuffle", Settings.shuffle)
        settings.put("imageIntervalMs", Settings.imageIntervalMs)
        val split = JSONArray()
        for (i in 0 until PlayerPool.MAX_PLAYERS) split.put(Settings.splitMode(context, i))
        settings.put("splitMode", split)
        json.put("settings", settings)

        return json.toString(2)
    }

    /** 备份文件里有多少条内容（导入前给用户看一眼） */
    fun describe(text: String): String {
        val json = JSONObject(text)
        val poolSize = json.optJSONArray("pool")?.length() ?: 0
        val favSize = json.optJSONArray("favorites")?.length() ?: 0
        return "$poolSize 条随机池内容、$favSize 条收藏"
    }

    /** 只取池子清单，用来先探一下这些文件现在有没有权限（不写任何东西） */
    fun poolFromText(text: String): List<String> {
        val json = JSONObject(text)
        if (json.optString("app") != APP_TAG) return emptyList()
        return json.optJSONArray("pool")?.toStringList().orEmpty()
    }

    /** 把备份写回去；覆盖池子、收藏和设置。返回一句给用户看的结果 */
    fun restore(context: Context, text: String): String {
        val json = JSONObject(text)
        if (json.optString("app") != APP_TAG) {
            throw IllegalArgumentException("这不是 FeedPlayer 的备份文件")
        }

        val poolUris = json.optJSONArray("pool")?.toStringList().orEmpty()
        val favUris = json.optJSONArray("favorites")?.toStringList().orEmpty()
        if (poolUris.isNotEmpty()) {
            context.getSharedPreferences(POOL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(POOL_KEY, poolUris.joinToString("\n"))
                .apply()
        }
        if (favUris.isNotEmpty()) {
            context.getSharedPreferences(FAV_PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(FAV_KEY, favUris.joinToString("\n"))
                .apply()
        }

        json.optJSONObject("settings")?.let { s ->
            if (s.has("autoNext")) Settings.setAutoNext(context, s.optBoolean("autoNext"))
            if (s.has("rotationLocked")) {
                Settings.setRotationLocked(context, s.optBoolean("rotationLocked"))
            }
            if (s.has("pip")) Settings.setPip(context, s.optBoolean("pip"))
            if (s.has("frameMode")) {
                val frame = s.optInt("frameMode", Settings.FRAME_FIT)
                Settings.setFrameMode(
                    context,
                    if (frame == Settings.FRAME_AUTO || frame == Settings.FRAME_FILL ||
                        frame == Settings.FRAME_FIT
                    ) frame else Settings.FRAME_FIT
                )
            }
            if (s.has("sharpen")) Settings.setSharpen(context, s.optBoolean("sharpen"))
            if (s.has("defaultSpeed")) {
                Settings.setDefaultSpeed(context, s.optDouble("defaultSpeed", 1.0).toFloat())
            }
            if (s.has("shuffle")) Settings.setShuffle(context, s.optBoolean("shuffle"))
            if (s.has("imageIntervalMs")) {
                Settings.setImageInterval(
                    context,
                    s.optLong("imageIntervalMs", Settings.imageIntervalMs)
                )
            }
            s.optJSONArray("splitMode")?.let { arr ->
                for (i in 0 until minOf(arr.length(), PlayerPool.MAX_PLAYERS)) {
                    val mode = arr.optInt(i, PlayerPool.MODE_LOOP)
                    if (mode in PlayerPool.MODE_LOOP..PlayerPool.MODE_RANDOM) {
                        Settings.setSplitMode(context, i, mode)
                    }
                }
            }
        }

        val counted = if (poolUris.isEmpty()) "池子是空的" else "随机池 ${poolUris.size} 条"
        return "配置已导入 · $counted"
    }
}
